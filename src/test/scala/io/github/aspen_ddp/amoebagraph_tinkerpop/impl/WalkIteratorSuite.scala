package io.github.aspen_ddp.amoebagraph_tinkerpop.impl

import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException
import org.scalatest.concurrent.{Eventually, ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}

import java.lang.ref.WeakReference
import java.util.concurrent.{Executors, LinkedBlockingQueue, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, ExecutionContext, Future, Promise}
import scala.concurrent.duration.*

class WalkIteratorSuite extends AnyFunSuite with Matchers with TimeLimitedTests with Eventually:

  // No test may hang: each is interrupted after this, and its blocked hasNext with it
  val timeLimit: Span = Span(60, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  // The fake walks' executor, standing in for Aspen's client context. Its threads are all started up front, so
  // that a count of the JVM's threads does not see them arrive
  private val pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new LinkedBlockingQueue[Runnable](),
    { (r: Runnable) =>
      val t = new Thread(r, "walk-iterator-suite")
      t.setDaemon(true)
      t
    }: ThreadFactory)
  pool.prestartAllCoreThreads()
  private given ec: ExecutionContext = ExecutionContext.fromExecutor(pool)

  /** A walk over `0 until n`, each `fn` run on `pool` after the previous one's future completes, as AmoebaGraph's
    * walks run. Records the highest index handed over, and fails with `failure` instead of handing over `failAt`
    */
  private final class FakeWalk(n: Int, failAt: Int = -1, failure: Throwable = null):
    val highest = new AtomicInteger(-1)
    private val result = Promise[Unit]()
    def future: Future[Unit] = result.future

    def apply(fn: Int => Future[Unit]): Future[Unit] =
      def step(i: Int): Future[Unit] =
        if i >= n then
          Future.unit
        else if i == failAt then
          Future.failed(failure)
        else
          Future(highest.accumulateAndGet(i, math.max)).flatMap(_ => fn(i)).flatMap(_ => step(i + 1))
      result.completeWith(Future.unit.flatMap(_ => step(0)))
      result.future

  test("yields every element in order"):
    val walk = new FakeWalk(100)
    val it = WalkIterator[Int](walk(_))
    val seen = scala.collection.mutable.ArrayBuffer[Int]()
    while it.hasNext do seen += it.next()
    seen.toList shouldBe (0 until 100).toList
    it.hasNext shouldBe false
    a[NoSuchElementException] should be thrownBy it.next()
    Await.result(walk.future, 10.seconds)

  test("an empty walk yields nothing"):
    val it = WalkIterator[Int](new FakeWalk(0)(_))
    it.hasNext shouldBe false

  test("the walk starts on the first hasNext"):
    val walk = new FakeWalk(10)
    val it = WalkIterator[Int](walk(_))
    Thread.sleep(100)
    walk.highest.get shouldBe -1
    it.hasNext shouldBe true
    walk.highest.get shouldBe 0
    it.close()

  test("never runs ahead by more than one element"):
    val walk = new FakeWalk(50)
    val it = WalkIterator[Int](walk(_))
    for k <- 1 to 50 do
      it.hasNext shouldBe true
      it.next() shouldBe k - 1
      // Time for a walk running ahead to do so
      Thread.sleep(5)
      walk.highest.get should be <= k + 1
    it.hasNext shouldBe false

  test("a failing walk fails hasNext"):
    val boom = new RuntimeException("boom")
    val it = WalkIterator[Int](new FakeWalk(10, failAt = 3, failure = boom)(_))
    (0 until 3).foreach(i => it.next() shouldBe i)
    val thrown = the[RuntimeException] thrownBy it.hasNext
    thrown shouldBe theSameInstanceAs(boom)
    // And again, not a silent end
    the[RuntimeException] thrownBy it.hasNext shouldBe theSameInstanceAs(boom)

  test("a walk failing at once fails hasNext"):
    val boom = new IllegalStateException("at once")
    val it = WalkIterator[Int](new FakeWalk(10, failAt = 0, failure = boom)(_))
    the[IllegalStateException] thrownBy it.hasNext shouldBe theSameInstanceAs(boom)

  test("close ends the walk"):
    val walk = new FakeWalk(100)
    val it = WalkIterator[Int](walk(_))
    it.next() shouldBe 0
    it.next() shouldBe 1
    it.close()
    // The walk's future completes (failed with the iterator's private WalkClosed), not reported by the iterator
    Await.ready(walk.future, 10.seconds)
    walk.future.value.get.isFailure shouldBe true
    walk.highest.get should be <= 2
    it.hasNext shouldBe false
    it.close()

  test("close before the walk starts never starts it"):
    val walk = new FakeWalk(10)
    val it = WalkIterator[Int](walk(_))
    it.close()
    it.hasNext shouldBe false
    walk.highest.get shouldBe -1

  test("abandoned walks hold no threads"):
    // Settled: threads of earlier work that are ending have ended
    Thread.sleep(500)
    val before = Thread.activeCount
    for _ <- 1 to 1000 do
      val it = WalkIterator[Int](new FakeWalk(100)(_))
      it.next() shouldBe 0
    // Dropped without close: until collected, each walk waits on its pending fn's future, which holds no thread
    eventually(timeout(Span(10, Seconds)), interval(Span(100, Millis))):
      pool.getActiveCount shouldBe 0
      pool.getQueue.size shouldBe 0
    Thread.sleep(500)
    Thread.activeCount should be <= before + 5

  test("an abandoned iterator ends its walk once collected"):
    val n = 1000
    // Built in a method of its own, so that no local of the test keeps an iterator reachable
    def abandon(): (Seq[Future[Unit]], Seq[WeakReference[AnyRef]]) =
      val made = (1 to n).map: _ =>
        val walk = new FakeWalk(100)
        val it = WalkIterator[Int](walk(_))
        it.next() shouldBe 0
        (walk.future, new WeakReference[AnyRef](it))
      (made.map(_._1), made.map(_._2))
    val (walks, iterators) = abandon()
    eventually(timeout(Span(30, Seconds)), interval(Span(100, Millis))):
      System.gc()
      iterators.count(_.get != null) shouldBe 0
      walks.count(!_.isCompleted) shouldBe 0
    // Ended by the iterator's close, not by running to their end
    walks.foreach(_.value.get.isFailure shouldBe true)

  test("ofSeq yields the sequence"):
    val it = WalkIterator.ofSeq(Seq("a", "b", "c"))
    val seen = scala.collection.mutable.ArrayBuffer[String]()
    while it.hasNext do seen += it.next()
    seen.toList shouldBe List("a", "b", "c")
    it.close()

  test("Blocking.await returns the value or rethrows the future's own exception"):
    Blocking.await(Future(42)) shouldBe 42
    val boom = new IllegalArgumentException("x")
    the[IllegalArgumentException] thrownBy Blocking.await(Future.failed[Int](boom)) shouldBe theSameInstanceAs(boom)
    Blocking.Timeout shouldBe 5.minutes

  /** Runs `body` on a thread of its own, interrupts it once it is waiting, and yields what it threw and whether its
    * interrupt flag was still set
    */
  private def interruptWhileWaiting(body: => Unit): (Throwable | Null, Boolean) =
    var thrown: Throwable | Null = null
    var flagged = false
    val t = new Thread(() =>
      try body
      catch case e: Throwable => thrown = e
      flagged = Thread.currentThread.isInterrupted)
    t.start()
    eventually(timeout(Span(10, Seconds)), interval(Span(10, Millis))):
      t.getState shouldBe Thread.State.TIMED_WAITING
    t.interrupt()
    t.join(10000)
    t.isAlive shouldBe false
    (thrown, flagged)

  test("an interrupt while blocked in hasNext ends the walk and throws TraversalInterruptedException"):
    val gate = Promise[Unit]()
    val handed = new AtomicInteger(0)
    val walked = Promise[Unit]()
    // Hands over 0, then waits on the gate (as on Aspen I/O) before handing over 1
    def walk(fn: Int => Future[Unit]): Future[Unit] =
      val f = Future.unit.flatMap(_ => fn(0)).flatMap(_ => gate.future).flatMap: _ =>
        handed.incrementAndGet()
        fn(1)
      walked.completeWith(f)
      f
    val it = WalkIterator[Int](walk)
    it.next() shouldBe 0
    val (thrown, flagged) = interruptWhileWaiting(it.hasNext)
    thrown shouldBe a[TraversalInterruptedException]
    flagged shouldBe true
    it.hasNext shouldBe false
    // The walk, let continue, finds its iterator closed: its fn fails and the walk ends without handing 1 over
    gate.success(())
    Await.ready(walked.future, 10.seconds)
    walked.future.value.get.isFailure shouldBe true
    handed.get shouldBe 1
    it.hasNext shouldBe false

  test("an interrupt while blocked in Blocking.await throws TraversalInterruptedException, keeping the flag"):
    val (thrown, flagged) = interruptWhileWaiting(Blocking.await(Promise[Int]().future))
    thrown shouldBe a[TraversalInterruptedException]
    flagged shouldBe true
