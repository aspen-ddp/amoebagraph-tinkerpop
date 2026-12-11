package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.error.ReadConflict
import org.apache.tinkerpop.gremlin.structure.{T, Vertex}
import org.apache.tinkerpop.gremlin.structure.util.TransactionException
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalInterruptedException
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}

import java.util.concurrent.{ExecutionException, ExecutorService, Executors}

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
