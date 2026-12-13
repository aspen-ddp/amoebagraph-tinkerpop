package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.{DatabaseConfig, GraphDatabase, IndexState, IndexedElement, PropertyIndex, SystemTaskSuite}
import io.github.aspen_ddp.aspen.{TestLoggingConfig, TestNetwork}
import io.github.aspen_ddp.aspen.client.{AspenClient, PoolObjectAllocatorId}
import io.github.aspen_ddp.aspen.common.metadata.HostId
import io.github.aspen_ddp.aspen.common.network.ExecuteSystemTask
import io.github.aspen_ddp.aspen.common.objects.Key
import io.github.aspen_ddp.aspen.compute.ServiceEntry
import io.github.aspen_ddp.aspen.compute.impl.SimpleDurableServiceExecutor
import io.github.aspen_ddp.aspen.compute.systemtask.{SystemTaskExecutorService, SystemTaskRunner}
import io.github.aspen_ddp.aspen.server.host.StoreThreadPool

import java.util.concurrent.{Executors, LinkedBlockingQueue, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext}
import scala.concurrent.duration.*

/** One in-memory Aspen system on real threads, which application threads, a test's own included, may block on.
  *
  * Aspen's `IntegrationTestSuite` runs its network in lockstep on a serial execution context that nothing may block
  * on. Here the `TestNetwork` is built directly: its bootstrap host runs on a `StoreThreadPool` (its stores on their
  * own threads, as `ThreadedHostSuite` in Aspen runs them), its client on a fixed pool of daemon threads, and a daemon
  * pump calls `handleEvents` every 10 ms, which keeps the host's join ceiling renewed (a test in lockstep drives that
  * itself). The network also drives its heartbeat (`driveHeartbeat`), as a production host runs one, so a transaction
  * that stalls ends (TransactionOutcomeUnknown at the client's give-up, and store expiry) instead of staying in flight
  * for good. The client records its own outcomes (`clientStatusCache`), so its reads see its own commits.
  *
  * It also runs Aspen system durable tasks (index builds, vertex cleanups) as an Aspen host would: the system task
  * service runs, and the pump hands the tasks it dispatches to a `SystemTaskRunner`. See `awaitIndex`.
  */
final class BlockingAspen:
  // Silences Aspen's logging, as Aspen's own builds do with a Tests.Setup, which a forked test JVM does not run
  locally:
    val _ = TestLoggingConfig

  // Never shut down: the host's last work may still submit continuations to it after shutdown (a rejection would
  // print). Its daemon threads end once idle for a second
  private val pool = new ThreadPoolExecutor(16, 16, 1, TimeUnit.SECONDS, new LinkedBlockingQueue[Runnable](),
    daemon("blocking-aspen-ec"))
  pool.allowCoreThreadTimeOut(true)
  private val ec: ExecutionContext = ExecutionContext.fromExecutorService(pool)

  private val net = new TestNetwork(ec, SystemTaskExecutorService :: GraphDatabase.typeFactories,
    threading = _ => new StoreThreadPool(maxThreads = 3),
    hostOptions = TestNetwork.HostOptions(clientStatusCache = true, driveHeartbeat = Some(200.millis)))

  // The system task service's periods are JVM-global; they stay fast for the life of this system
  SystemTaskSuite.fastPeriods(true)
  private val executor = new SimpleDurableServiceExecutor(client, HostId.BootstrapHostId,
    client.backgroundTaskManager, leaseDuration = 2000.millis, renewalInterval = 200.millis,
    minScanInterval = 40.millis, maxScanInterval = 80.millis, claimDelayPerService = 0.millis)
  private val runner =
    given ExecutionContext = ec
    val statePtr = Await.result(
      executor.servicesTkvl.get(Key(SystemTaskExecutorService.ServiceUUID))
        .map(vs => ServiceEntry.decode(vs.get.value.bytes).statePointer), 60.seconds)
    new SystemTaskRunner(client, statePtr, HostId.BootstrapHostId)

  private val pump = Executors.newSingleThreadScheduledExecutor(daemon("blocking-aspen-pump"))
  pump.scheduleWithFixedDelay(() =>
    net.handleEvents()
    net.takeCapturedHostMessages().foreach:
      case m: ExecuteSystemTask => runner.receive(m)
      case _ => ()
  , 10, 10, TimeUnit.MILLISECONDS)

  private val databases = new AtomicInteger(0)

  /** Registers `GraphDatabase.typeFactories` */
  def client: AspenClient = net.client

  /** A database of a unique name, of the default configuration (both allocators the bootstrap pool) with `config`
    * applied. Returns once it is created and its creation's transactions have settled: the client makes a single
    * attempt at each, so reads issued before then are flaky
    */
  def newDatabase(config: DatabaseConfig => DatabaseConfig = identity): GraphDatabase =
    newNamedDatabase(config)._2

  /** As `newDatabase`, with the unique name it was given */
  def newNamedDatabase(config: DatabaseConfig => DatabaseConfig = identity): (String, GraphDatabase) =
    val allocator = PoolObjectAllocatorId(net.radicle.poolId)
    val name = s"db-${databases.incrementAndGet()}"
    val db = Await.result(GraphDatabase.create(client, name, config(DatabaseConfig(allocator, allocator))), 60.seconds)
    awaitTransactionsSettled()
    (name, db)

  /** Blocks until no host has a transaction in flight. Fails after 60 s with every in-flight transaction's state
    * (TestNetwork.transactionStatus), which Aspen's silenced logging would otherwise hide
    */
  def awaitTransactionsSettled(): Unit =
    try Await.result(net.waitForTransactionsToComplete(), 60.seconds)
    catch case e: java.util.concurrent.TimeoutException =>
      val status = net.transactionStatus()
      System.err.println(s"BlockingAspen: transactions still in flight after 60 s:\n$status")
      throw AssertionError(s"transactions still in flight after 60 s:\n$status", e)

  /** Blocks, polling `listIndexes` every 50 ms, until the index on (label, key) of `element`s is in `state`; yields it
    * as then listed. Fails after 120 s, naming the index and its last state. The index builds as the system task
    * runner runs its build task
    */
  def awaitIndex(db: GraphDatabase, label: String, key: String, element: IndexedElement = IndexedElement.Vertex,
                 state: IndexState = IndexState.Ready): PropertyIndex =
    val deadline = System.nanoTime() + 120.seconds.toNanos
    var last: Option[PropertyIndex] = None
    while
      last = Await.result(db.listIndexes(), 60.seconds)
        .find(i => i.element == element && i.label == label && i.key == key)
      !last.exists(_.state == state)
    do
      if System.nanoTime() > deadline then
        throw AssertionError(s"the $element index on $label.$key is still $last, not $state")
      Thread.sleep(50)
    last.get

  /** While `drop`, every transaction message is dropped: a commit stalls, retransmitting, until it is lifted */
  def dropTransactionMessages(drop: Boolean): Unit =
    net.dropTxMessage = _ => drop

  /** Stops the pump, the host's threads and the client. Crash-only: whatever is in flight is dropped. The client's
    * pool is left to idle out
    */
  def shutdown(): Unit =
    pump.shutdownNow()
    net.stopDrivingHeartbeat()
    runner.shutdown()
    executor.shutdown()
    SystemTaskSuite.fastPeriods(false)
    net.smgr.threading.shutdown()
    client.shutdown()

  private def daemon(name: String): java.util.concurrent.ThreadFactory = r =>
    val t = new Thread(r, name)
    t.setDaemon(true)
    t

object BlockingAspen:
  /** One per test JVM, for the conformance suites, each of whose graphs is a new database. Never shut down: the
    * forked test JVM ends with it
    */
  lazy val shared: BlockingAspen = BlockingAspen()
