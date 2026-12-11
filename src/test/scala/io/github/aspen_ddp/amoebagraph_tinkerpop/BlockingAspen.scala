package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.{DatabaseConfig, GraphDatabase}
import io.github.aspen_ddp.aspen.{TestLoggingConfig, TestNetwork}
import io.github.aspen_ddp.aspen.client.{AspenClient, PoolObjectAllocatorId}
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
  * itself). The client records its own outcomes (`clientStatusCache`), so its reads see its own commits.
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

  private val net = new TestNetwork(ec, GraphDatabase.typeFactories,
    threading = _ => new StoreThreadPool(maxThreads = 3),
    hostOptions = TestNetwork.HostOptions(clientStatusCache = true))

  private val pump = Executors.newSingleThreadScheduledExecutor(daemon("blocking-aspen-pump"))
  pump.scheduleWithFixedDelay(() => net.handleEvents(), 10, 10, TimeUnit.MILLISECONDS)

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
    Await.result(net.waitForTransactionsToComplete(), 60.seconds)
    (name, db)

  /** While `drop`, every transaction message is dropped: a commit stalls, retransmitting, until it is lifted */
  def dropTransactionMessages(drop: Boolean): Unit =
    net.dropTxMessage = _ => drop

  /** Stops the pump, the host's threads and the client. Crash-only: whatever is in flight is dropped. The client's
    * pool is left to idle out
    */
  def shutdown(): Unit =
    pump.shutdownNow()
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
