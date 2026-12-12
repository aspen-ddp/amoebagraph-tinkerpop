package io.github.aspen_ddp.amoebagraph_tinkerpop.service

import io.github.aspen_ddp.amoebagraph.IndexedElement
import org.apache.tinkerpop.gremlin.structure.T
import org.apache.tinkerpop.gremlin.structure.service.Service
import io.github.aspen_ddp.amoebagraph.error.{IndexAlreadyExists, IndexNotFound}
import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import scala.jdk.CollectionConverters.*

/** `g.call()` services declaring, dropping and listing property indexes */
class IndexServicesSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with TimeLimitedTests:

  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def withGraph(body: (AmoebaTinkerGraph, GraphTraversalSource) => Unit): Unit =
    val db = aspen.newDatabase()
    val graph = AmoebaTinkerGraph.open(db)
    body(graph, graph.traversal())

  private def call(g: GraphTraversalSource, name: String, params: (String, AnyRef)*): List[java.util.Map[String, AnyRef]] =
    g.call[java.util.Map[String, AnyRef]](name, params.toMap.asJava).toList.asScala.toList

  private def list(g: GraphTraversalSource) = call(g, "amoeba.index.list")

  test("declare, list, await, drop"):
    withGraph: (graph, g) =>
      val declared = call(g, "amoeba.index.declare", "label" -> "person", "key" -> "email", "unique" -> java.lang.Boolean.TRUE)
      declared.size shouldBe 1
      val m = declared.head
      m.get("element") shouldBe "vertex"
      m.get("label") shouldBe "person"
      m.get("key") shouldBe "email"
      m.get("unique") shouldBe java.lang.Boolean.TRUE
      Set("Building", "Ready") should contain (m.get("state"))
      list(g).map(i => (i.get("label"), i.get("key"))) shouldBe List(("person", "email"))
      aspen.awaitIndex(graph.db, "person", "email")
      val ready = list(g).head
      ready.get("state") shouldBe "Ready"
      ready.containsKey("indexed") shouldBe false
      ready.containsKey("reason") shouldBe false

      val dropped = call(g, "amoeba.index.drop", "label" -> "person", "key" -> "email")
      dropped.size shouldBe 1
      dropped.head.get("state") shouldBe "Ready"
      dropped.head.get("key") shouldBe "email"
      list(g) shouldBe empty

  test("an edge index, unique defaulting to false"):
    withGraph: (graph, g) =>
      val m = call(g, "amoeba.index.declare", "label" -> "knows", "key" -> "since", "element" -> "edge").head
      m.get("element") shouldBe "edge"
      m.get("unique") shouldBe java.lang.Boolean.FALSE
      aspen.awaitIndex(graph.db, "knows", "since", IndexedElement.Edge)
      list(g).head.get("element") shouldBe "edge"
      call(g, "amoeba.index.drop", "label" -> "knows", "key" -> "since", "element" -> "edge").head.get("element") shouldBe "edge"
      list(g) shouldBe empty

  test("errors carry AmoebaGraph's message"):
    withGraph: (graph, g) =>
      call(g, "amoeba.index.declare", "label" -> "person", "key" -> "name")
      val dup = intercept[Exception](call(g, "amoeba.index.declare", "label" -> "person", "key" -> "name"))
      Iterator.iterate[Throwable](dup)(_.getCause).takeWhile(_ != null).exists(_.isInstanceOf[IndexAlreadyExists]) shouldBe true
      val dupMessage = Iterator.iterate[Throwable](dup)(_.getCause).takeWhile(_ != null).collectFirst { case e: IndexAlreadyExists => e.getMessage }.get
      dup.getMessage should include (dupMessage)

      val absent = intercept[Exception](call(g, "amoeba.index.drop", "label" -> "person", "key" -> "nope"))
      val absentMessage = Iterator.iterate[Throwable](absent)(_.getCause).takeWhile(_ != null).collectFirst { case e: IndexNotFound => e.getMessage }.get
      absent.getMessage should include (absentMessage)

  test("bad parameters are IllegalArgumentExceptions naming the parameter"):
    withGraph: (graph, g) =>
      def bad(name: String, params: (String, AnyRef)*): IllegalArgumentException =
        val e = intercept[Exception](call(g, name, params*))
        Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).collectFirst { case i: IllegalArgumentException => i }.get
      bad("amoeba.index.declare", "label" -> "person").getMessage should include ("key")
      bad("amoeba.index.declare", "key" -> "name").getMessage should include ("label")
      bad("amoeba.index.drop", "label" -> "person").getMessage should include ("key")
      bad("amoeba.index.declare", "label" -> "person", "key" -> "name", "element" -> "node").getMessage should include ("element")
      bad("amoeba.index.declare", "label" -> "person", "key" -> "name", "unique" -> "yes").getMessage should include ("unique")
      bad("amoeba.index.declare", "label" -> "person", "key" -> "name", "uniqe" -> java.lang.Boolean.TRUE).getMessage should include ("uniqe")
      bad("amoeba.index.drop", "label" -> "person", "key" -> "name", "uniqe" -> java.lang.Boolean.TRUE).getMessage should include ("uniqe")
      bad("amoeba.index.list", "extra" -> "x").getMessage should include ("extra")
      list(g) shouldBe empty

  test("a service call is independent of the thread's open transaction"):
    withGraph: (graph, g) =>
      graph.addVertex(T.label, "person", "name", "buffered")
      call(g, "amoeba.index.declare", "label" -> "person", "key" -> "name")
      graph.tx().rollback()
      list(g).map(_.get("key")) shouldBe List("name")
      g.V().toList.size shouldBe 0

  test("a service is refused mid-traversal"):
    withGraph: (graph, g) =>
      val e = intercept[Exception](g.V().call("amoeba.index.list").toList)
      Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).map(_.getMessage).mkString(" | ") should include (
        Service.Exceptions.cannotUseMidTraversal)

  test("the services are described by the directory"):
    withGraph: (graph, g) =>
      g.call().toList.asScala.map(_.toString).toSet should contain allOf (
        "amoeba.index.declare", "amoeba.index.drop", "amoeba.index.list")
      graph.getServiceRegistry should be theSameInstanceAs graph.getServiceRegistry
