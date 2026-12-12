package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.IndexedElement
import org.apache.tinkerpop.gremlin.structure.{T, Vertex}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import scala.concurrent.Await
import scala.concurrent.duration.*

/** AmoebaGraph's unique and size errors as TinkerPop errors an application can recognise */
class IndexErrorsSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with TimeLimitedTests:

  val timeLimit: Span = Span(300, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def await[A](f: scala.concurrent.Future[A]): A = Await.result(f, 60.seconds)

  private val Big = "x" * 300

  test("a duplicate unique value fails the commit with UniqueConstraintViolation"):
    val db = aspen.newDatabase()
    val graph = AmoebaTinkerGraph.open(db)
    await(db.declareIndex("person", "email", true, IndexedElement.Vertex))
    await(db.declareIndex("knows", "ref", true, IndexedElement.Edge))
    aspen.awaitIndex(db, "person", "email")
    aspen.awaitIndex(db, "knows", "ref", IndexedElement.Edge)
    val a = graph.addVertex(T.label, "person", "email", "a@x")
    val b = graph.addVertex(T.label, "person")
    a.addEdge("knows", b, "ref", "r1")
    graph.tx().commit()

    graph.addVertex(T.label, "person", "email", "a@x")
    val v = intercept[UniqueConstraintViolation](graph.tx().commit())
    (v.label, v.key) shouldBe ("person", "email")

    graph.vertices(a.id()).next().addEdge("knows", graph.vertices(b.id()).next(), "ref", "r1")
    val e = intercept[UniqueConstraintViolation](graph.tx().commit())
    (e.label, e.key) shouldBe ("knows", "ref")
    graph.close()

  test("an oversized value of an indexed key is refused when set"):
    val db = aspen.newDatabase()
    val graph = AmoebaTinkerGraph.open(db)
    await(db.declareIndex("person", "name", false, IndexedElement.Vertex))
    await(db.declareIndex("knows", "note", false, IndexedElement.Edge))
    val a = graph.addVertex(T.label, "person")
    val b = graph.addVertex(T.label, "person")
    val edge = a.addEdge("knows", b)
    graph.tx().commit()

    intercept[IllegalArgumentException](graph.vertices(a.id()).next().property("name", Big))
      .getMessage should (include("person") and include("name"))
    intercept[IllegalArgumentException](graph.addVertex(T.label, "person", "name", Big))
    intercept[IllegalArgumentException](a.addEdge("knows", b, "note", Big))
    intercept[IllegalArgumentException](graph.edges(edge.id()).next().property("note", Big))
    graph.tx().rollback()

    // An unindexed key or label, and a value within the limit
    val c = graph.addVertex(T.label, "person")
    c.property("other", Big)
    graph.addVertex(T.label, "robot", "name", Big)
    c.addEdge("likes", c, "note", Big)
    c.property("name", "x" * 250)
    graph.tx().commit()
    graph.close()

  test("an index declared after the value was set refuses it at commit"):
    val db = aspen.newDatabase()
    val graph = AmoebaTinkerGraph.open(db)
    graph.addVertex(T.label, "person", "name", Big)
    val declared = new Thread(() => await(db.declareIndex("person", "name", false, IndexedElement.Vertex)))
    declared.start()
    declared.join()
    val e = intercept[IndexedValueRefused](graph.tx().commit())
    (e.label, e.key) shouldBe ("person", "name")
    graph.close()
