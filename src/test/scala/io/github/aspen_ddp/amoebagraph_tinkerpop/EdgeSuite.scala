package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.tinkerpop.gremlin.structure.{Direction, Edge, Graph, T, Vertex}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.UUID
import scala.jdk.CollectionConverters.*

/** Edge handles, their properties, and the graph's and vertices' edge reads, through the thread's transaction */
class EdgeSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll:

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def newGraph(): AmoebaTinkerGraph = AmoebaTinkerGraph.open(aspen.newDatabase())

  private def ids(it: java.util.Iterator[? <: org.apache.tinkerpop.gremlin.structure.Element]): List[AnyRef] =
    it.asScala.map(_.id()).toList

  test("added edge is read back with its properties"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val b = graph.addVertex(T.id, "b")
    val e = a.addEdge("knows", b, T.id, java.lang.Long.valueOf(7L), "weight", java.lang.Double.valueOf(0.5))
    e.id() shouldBe java.lang.Long.valueOf(7L)
    e.label() shouldBe "knows"
    e.outVertex() shouldBe a
    e.inVertex() shouldBe b
    graph.tx().commit()
    val read = graph.edges(Integer.valueOf(7)).next()
    read shouldBe e
    read.hashCode() shouldBe e.hashCode()
    read.label() shouldBe "knows"
    read.value[java.lang.Double]("weight") shouldBe java.lang.Double.valueOf(0.5)
    read.outVertex().id() shouldBe "a"
    read.inVertex().id() shouldBe "b"
    read.vertices(Direction.BOTH).asScala.map(_.id()).toList shouldBe List("a", "b")
    read.toString shouldBe "e[7][a-knows->b]"
    graph.traversal().E().hasLabel("knows").values[java.lang.Double]("weight").toList.asScala shouldBe
      List(java.lang.Double.valueOf(0.5))

  test("generated edge ids are UUIDs"):
    val graph = newGraph()
    val e = graph.addVertex(T.id, "a").addEdge("x", graph.addVertex(T.id, "b"))
    e.id() shouldBe a[UUID]

  test("addEdge to a missing vertex fails at once"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val ghost = graph.addVertex(T.id, "ghost")
    graph.tx().commit()
    ghost.remove()
    graph.tx().commit()
    val e = the[java.util.NoSuchElementException] thrownBy a.addEdge("x", ghost)
    e.getMessage shouldBe AmoebaTinkerGraph.vertexNotFound("ghost").getMessage
    // The out vertex too
    an[java.util.NoSuchElementException] should be thrownBy ghost.addEdge("x", a)
    an[IllegalArgumentException] should be thrownBy a.addEdge("x", null)
    an[IllegalArgumentException] should be thrownBy a.addEdge("", a)
    graph.edges().hasNext shouldBe false

  test("duplicate edge id fails at once"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    a.addEdge("x", a, T.id, "e1")
    graph.tx().commit()
    val e = the[IllegalArgumentException] thrownBy a.addEdge("x", a, T.id, "e1")
    e.getMessage shouldBe Graph.Exceptions.edgeWithIdAlreadyExists("e1").getMessage
    a.addEdge("x", a, T.id, "e2")
    an[IllegalArgumentException] should be thrownBy a.addEdge("x", a, T.id, "e2")
    // An edge may have a vertex's id
    a.addEdge("x", a, T.id, "a").id() shouldBe "a"
    val f = the[UnsupportedOperationException] thrownBy a.addEdge("x", a, T.id, java.lang.Float.valueOf(1.5f))
    f.getMessage shouldBe Edge.Exceptions.userSuppliedIdsOfThisTypeNotSupported().getMessage

  test("out, in and both edges and vertices, by label"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val b = graph.addVertex(T.id, "b")
    val c = graph.addVertex(T.id, "c")
    a.addEdge("knows", b, T.id, "ab")
    a.addEdge("likes", c, T.id, "ac")
    c.addEdge("knows", a, T.id, "ca")
    graph.tx().commit()
    ids(a.edges(Direction.OUT)).toSet shouldBe Set("ab", "ac")
    ids(a.edges(Direction.IN)) shouldBe List("ca")
    ids(a.edges(Direction.BOTH)).toSet shouldBe Set("ab", "ac", "ca")
    ids(a.edges(Direction.OUT, "knows")) shouldBe List("ab")
    ids(a.edges(Direction.BOTH, "knows", "likes")).toSet shouldBe Set("ab", "ac", "ca")
    ids(a.edges(Direction.OUT, "none")) shouldBe Nil
    ids(a.vertices(Direction.OUT)).toSet shouldBe Set("b", "c")
    ids(a.vertices(Direction.IN)) shouldBe List("c")
    ids(a.vertices(Direction.BOTH)).toSet shouldBe Set("b", "c")
    ids(a.vertices(Direction.OUT, "likes")) shouldBe List("c")
    a.vertices(Direction.OUT, "likes").next().label() shouldBe Vertex.DEFAULT_LABEL
    graph.traversal().V("a").out("knows").id().toList.asScala shouldBe List("b")

  test("self-loop comes twice from bothE and both"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    a.addEdge("me", a, T.id, "loop")
    graph.tx().commit()
    ids(a.edges(Direction.BOTH)) shouldBe List("loop", "loop")
    ids(a.vertices(Direction.BOTH)) shouldBe List("a", "a")
    ids(a.edges(Direction.OUT)) shouldBe List("loop")

  test("edge property set and removed"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val e = a.addEdge("x", a, T.id, "e")
    graph.tx().commit()
    val p = e.property("w", Integer.valueOf(1))
    p.key() shouldBe "w"
    p.value() shouldBe Integer.valueOf(1)
    p.element() shouldBe e
    e.property("name", "n")
    graph.tx().commit()
    e.keys().asScala shouldBe Set("w", "name")
    e.properties[AnyRef]("w").asScala.map(_.value()).toList shouldBe List(Integer.valueOf(1))
    e.property[Integer]("w").remove()
    e.property("name", null) shouldBe org.apache.tinkerpop.gremlin.structure.Property.empty()
    graph.tx().commit()
    e.keys().asScala shouldBe Set()
    e.property[Integer]("w").isPresent shouldBe false
    val big = AmoebaTinkerGraph.open(aspen.newDatabase(_.copy(absoluteValueLimit = 1024)))
    val bv = big.addVertex()
    an[IllegalArgumentException] should be thrownBy bv.addEdge("x", bv, "big", "x" * 2000)

  test("removing a vertex removes its edges"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val b = graph.addVertex(T.id, "b")
    a.addEdge("x", b)
    b.addEdge("y", a)
    graph.tx().commit()
    graph.traversal().E().count().next() shouldBe 2L
    a.remove()
    graph.tx().commit()
    graph.traversal().E().count().next() shouldBe 0L
    b.edges(Direction.BOTH).hasNext shouldBe false

  test("removed edge handle fails elementAlreadyRemoved"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    val e = a.addEdge("x", a, T.id, "gone", "w", Integer.valueOf(1))
    graph.tx().commit()
    e.remove()
    val ex = the[IllegalStateException] thrownBy e.property[Integer]("w")
    ex.getMessage shouldBe "Edge with id gone was removed."
    graph.tx().commit()
    an[IllegalStateException] should be thrownBy e.properties[AnyRef]()
    graph.edges("gone").hasNext shouldBe false

  test("edges with no ids walks all"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    (1 to 30).foreach(i => a.addEdge("x", a, T.id, java.lang.Long.valueOf(i.toLong)))
    graph.tx().commit()
    graph.edges().asScala.map(_.id().asInstanceOf[java.lang.Long].longValue).toSet shouldBe (1L to 30L).toSet
    // Ids and edges, absent ones skipped
    val two = graph.edges(Integer.valueOf(2)).next()
    ids(graph.edges(Integer.valueOf(2), Integer.valueOf(3), Integer.valueOf(99))) shouldBe
      List(java.lang.Long.valueOf(2L), java.lang.Long.valueOf(3L))
    ids(graph.edges(two, graph.edges(Integer.valueOf(3)).next())) shouldBe
      List(java.lang.Long.valueOf(2L), java.lang.Long.valueOf(3L))
    // A mix of elements and plain ids
    val e = the[IllegalArgumentException] thrownBy graph.edges(two, Integer.valueOf(3))
    e.getMessage shouldBe AmoebaTinkerGraph.idArgsMustBeEitherIdOrElement().getMessage

  test("edgesWithLabels walks its labels in turn"):
    val graph = newGraph()
    val a = graph.addVertex(T.id, "a")
    a.addEdge("knows", a, T.id, "k")
    a.addEdge("likes", a, T.id, "l")
    a.addEdge("hates", a, T.id, "h")
    graph.tx().commit()
    graph.edgesWithLabels(Set("knows", "likes")).asScala.map(_.id()).toSet shouldBe Set("k", "l")
    graph.edgesWithLabels(Set("none")).hasNext shouldBe false
