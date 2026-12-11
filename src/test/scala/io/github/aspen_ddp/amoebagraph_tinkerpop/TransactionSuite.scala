package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.error.ReadConflict
import org.apache.tinkerpop.gremlin.structure.{Direction, T, Vertex}
import org.apache.tinkerpop.gremlin.structure.util.TransactionException
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}

import java.util.concurrent.{ExecutionException, ExecutorService, Executors}
import scala.jdk.CollectionConverters.*

/** The thread-local transaction: each thread's reads and writes, commit and rollback */
class TransactionSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with Eventually:

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def newGraph(): AmoebaTinkerGraph = AmoebaTinkerGraph.open(aspen.newDatabase())

  /** Two threads, A and B, each running what it is given in turn; a failure is rethrown as itself */
  private def withThreads(body: (ExecutorService, ExecutorService) => Unit): Unit =
    val a = Executors.newSingleThreadExecutor()
    val b = Executors.newSingleThreadExecutor()
    try body(a, b)
    finally
      a.shutdownNow()
      b.shutdownNow()

  private def on[A](thread: ExecutorService)(fn: => A): A =
    try thread.submit(() => fn).get()
    catch case e: ExecutionException => throw e.getCause

  test("rollback discards"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "v", "name", "a")
    graph.tx().rollback()
    graph.vertices("v").hasNext shouldBe false
    graph.addVertex(T.id, "w", "name", "a")
    graph.tx().commit()
    val w = graph.vertices("w").next()
    w.property("name", "b")
    graph.tx().rollback()
    w.value[String]("name") shouldBe "a"
    graph.tx().isOpen shouldBe true
    graph.tx().commit()
    graph.tx().isOpen shouldBe false

  test("read-only commit never conflicts"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "v", "name", "a")
    graph.tx().commit()
    withThreads: (a, b) =>
      on(a)(v.value[String]("name")) shouldBe "a"
      on(b):
        v.property("name", "b")
        graph.tx().commit()
      on(a)(graph.tx().commit())
      on(a)(v.value[String]("name")) shouldBe "b"

  test("write conflict fails TransactionException with ReadConflict cause"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "v", "name", "a")
    val w = graph.addVertex(T.id, "w")
    graph.tx().commit()
    withThreads: (a, b) =>
      on(a)(v.value[String]("name")) shouldBe "a"
      on(b):
        v.property("name", "b")
        graph.tx().commit()
      on(a)(w.property("seen", "a"))
      val e = the[TransactionException] thrownBy on(a)(graph.tx().commit())
      e.getCause.isInstanceOf[ReadConflict] shouldBe true
      e.getMessage shouldBe e.getCause.getMessage
      // The failed transaction is gone: the next one starts afresh
      on(a)(graph.tx().isOpen) shouldBe false
      on(a)(w.keys().isEmpty) shouldBe true

  test("handles cross threads and commits"):
    val graph = newGraph()
    withThreads: (a, b) =>
      val v: Vertex = on(a):
        val v = graph.addVertex(T.id, "v", "name", "a")
        graph.tx().commit()
        v
      on(b)(v.value[String]("name")) shouldBe "a"
      on(a):
        v.property("name", "b")
        graph.tx().commit()
      on(a)(v.value[String]("name")) shouldBe "b"
      // B's transaction read "a" before A's second commit: it sees that commit once it starts afresh
      on(b)(graph.tx().rollback())
      on(b)(v.value[String]("name")) shouldBe "b"
      on(b)(v.property("name", "c"))
      on(a)(v.value[String]("name")) shouldBe "b"
      on(b)(v.value[String]("name")) shouldBe "c"
      on(b)(graph.tx().rollback())

  test("an iterator outlives its transaction's commit: it walks on in the transaction it started in"):
    val graph = newGraph()
    Seq("a", "b", "c").foreach(id => graph.addVertex(T.id, id))
    graph.tx().commit()
    val readOnly = graph.vertices()
    val first = readOnly.next().id()
    graph.tx().commit()
    graph.tx().isOpen shouldBe false
    (first :: readOnly.asScala.map(_.id()).toList).toSet shouldBe Set("a", "b", "c")
    // With writes: the walk still yields the elements its transaction created, now committed, once each
    graph.addVertex(T.id, "x")
    graph.addVertex(T.id, "0")
    val written = graph.vertices()
    val next = written.next().id()
    graph.tx().commit()
    val all = next :: written.asScala.map(_.id()).toList
    all.sortBy(_.toString) shouldBe List("0", "a", "b", "c", "x")
    // After a rollback too: it still sees the writes rolled back
    graph.addVertex(T.id, "y")
    val rolledBack = graph.vertices()
    val one = rolledBack.next().id()
    graph.tx().rollback()
    (one :: rolledBack.asScala.map(_.id()).toList) should contain ("y")
    graph.vertices("y").hasNext shouldBe false

  test("a far vertex removed mid-walk fails the walk, removed in the transaction or by another"):
    val graph = newGraph()
    def star(): Vertex =
      val a = graph.addVertex()
      a.addEdge("e", graph.addVertex(T.id, s"${a.id()}-b"))
      a.addEdge("e", graph.addVertex(T.id, s"${a.id()}-c"))
      graph.tx().commit()
      a
    // Removed by the walk's own transaction, after the walk read the edges
    val own = star()
    val ownWalk = own.vertices(Direction.OUT)
    val ownFirst = ownWalk.next().id().toString
    graph.vertices(other(own, ownFirst)).next().remove()
    a[NoSuchElementException] should be thrownBy ownWalk.hasNext
    graph.tx().rollback()
    // Removed and committed by another transaction
    val theirs = star()
    withThreads: (x, y) =>
      val (walk, first) = on(x):
        val walk = theirs.vertices(Direction.OUT)
        (walk, walk.next().id().toString)
      on(y):
        graph.vertices(other(theirs, first)).next().remove()
        graph.tx().commit()
      val e = the[NoSuchElementException] thrownBy on(x)(walk.hasNext)
      e.getMessage should include ("does not exist")

  /** The far end of the star's two edges that is not `first` */
  private def other(center: Vertex, first: String): String =
    val (b, c) = (s"${center.id()}-b", s"${center.id()}-c")
    if first == b then c else b

  test("an interrupted commit fails TransactionException, may have committed, and keeps the interrupt"):
    val graph = newGraph()
    withThreads: (worker, _) =>
      val (thrown, flagged) = on(worker):
        graph.addVertex(T.id, "v")
        // The commit starts, and the wait for it is interrupted at once
        Thread.currentThread.interrupt()
        val e = intercept[TransactionException](graph.tx().commit())
        (e, Thread.interrupted())
      thrown.getCause shouldBe a[TraversalInterruptedException]
      thrown.getMessage should include ("may have committed")
      flagged shouldBe true
    // It ran on, and committed
    eventually(timeout(Span(30, Seconds)), interval(Span(100, Millis))):
      // Each look in a new transaction: one remembers what it read
      graph.tx().rollback()
      graph.vertices("v").hasNext shouldBe true
