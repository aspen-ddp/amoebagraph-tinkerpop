package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.tinkerpop.gremlin.structure.{Direction, T, Vertex, VertexProperty}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import java.util.UUID
import scala.jdk.CollectionConverters.*

/** Vertex handles, their properties, and the graph's vertex reads, through the thread's transaction */
class VertexSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with TimeLimitedTests:

  // No test may hang
  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def newGraph(): AmoebaTinkerGraph = AmoebaTinkerGraph.open(aspen.newDatabase())

  test("added vertex is read back after commit"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, java.lang.Long.valueOf(1L), T.label, "person", "name", "marko",
      "age", Integer.valueOf(29))
    v.id() shouldBe java.lang.Long.valueOf(1L)
    v.label() shouldBe "person"
    graph.tx().commit()
    val g = graph.traversal()
    g.V(Integer.valueOf(1)).values[String]("name").toList.asScala shouldBe List("marko")
    val read = graph.vertices(java.lang.Long.valueOf(1L)).next()
    read.label() shouldBe "person"
    read.value[Integer]("age") shouldBe Integer.valueOf(29)
    read shouldBe v
    read.hashCode() shouldBe v.hashCode()
    read.toString shouldBe "v[1]"

  test("generated ids are UUIDs"):
    val graph = newGraph()
    val v = graph.addVertex()
    v.id() shouldBe a[UUID]
    v.label() shouldBe Vertex.DEFAULT_LABEL
    graph.tx().commit()
    graph.vertices(v.id()).asScala.toList shouldBe List(v)

  test("integer id finds the long-id vertex"):
    val graph = newGraph()
    graph.addVertex(T.id, java.lang.Long.valueOf(1L))
    graph.tx().commit()
    graph.vertices(Integer.valueOf(1)).asScala.map(_.id()).toList shouldBe List(java.lang.Long.valueOf(1L))

  test("duplicate id fails at once"):
    val graph = newGraph()
    graph.addVertex(T.id, "a")
    graph.tx().commit()
    val e = the[IllegalArgumentException] thrownBy graph.addVertex(T.id, "a")
    e.getMessage shouldBe org.apache.tinkerpop.gremlin.structure.Graph.Exceptions.vertexWithIdAlreadyExists("a")
      .getMessage
    // In the same transaction too
    graph.addVertex(T.id, "b")
    an[IllegalArgumentException] should be thrownBy graph.addVertex(T.id, "b")

  test("float id is refused"):
    val graph = newGraph()
    val e = the[UnsupportedOperationException] thrownBy graph.addVertex(T.id, java.lang.Float.valueOf(1.5f))
    e.getMessage shouldBe Vertex.Exceptions.userSuppliedIdsOfThisTypeNotSupported().getMessage

  test("property set, read, removed"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "v")
    graph.tx().commit()
    val p = v.property("name", "marko")
    p.key() shouldBe "name"
    p.value() shouldBe "marko"
    p.element() shouldBe v
    v.value[String]("name") shouldBe "marko"
    graph.tx().commit()
    v.property[String]("name").value() shouldBe "marko"
    v.property("name", "vadas")
    v.property("weight", java.lang.Double.valueOf(0.5))
    graph.tx().commit()
    v.properties[AnyRef]().asScala.map(p => p.key() -> p.value()).toMap shouldBe
      Map("name" -> "vadas", "weight" -> java.lang.Double.valueOf(0.5))
    v.keys().asScala shouldBe Set("name", "weight")
    v.property[String]("name").remove()
    graph.tx().commit()
    v.property[String]("name").isPresent shouldBe false
    v.keys().asScala shouldBe Set("weight")

  test("cardinality list is refused"):
    val graph = newGraph()
    val v = graph.addVertex()
    val e = the[UnsupportedOperationException] thrownBy v.property(VertexProperty.Cardinality.list, "name", "a")
    e.getMessage shouldBe VertexProperty.Exceptions.multiPropertiesNotSupported().getMessage
    // single is the cardinality of every key
    v.property(VertexProperty.Cardinality.single, "name", "a").value() shouldBe "a"
    graph.features().vertex().getCardinality("name") shouldBe VertexProperty.Cardinality.single

  test("meta-properties are refused"):
    val graph = newGraph()
    val v = graph.addVertex()
    val p = v.property("name", "a")
    p.properties[AnyRef]().hasNext shouldBe false
    val e = the[UnsupportedOperationException] thrownBy p.property("since", Integer.valueOf(1))
    e.getMessage shouldBe VertexProperty.Exceptions.metaPropertiesNotSupported().getMessage
    an[UnsupportedOperationException] should be thrownBy v.property("other", "b", "since", Integer.valueOf(1))

  // TinkerPop 3.8 has no propertyValueCanNotBeNull: a provider without null support treats a null value as no value,
  // as its PropertyTest's shouldNotAllowNull* tests and TinkerGraph do
  test("null value is refused"):
    val graph = newGraph()
    graph.features().vertex().supportsNullPropertyValues() shouldBe false
    val v = graph.addVertex("name", null, "age", Integer.valueOf(3))
    v.keys().asScala shouldBe Set("age")
    v.property("age", null) shouldBe VertexProperty.empty()
    v.keys().asScala shouldBe Set()
    graph.tx().commit()
    v.keys().asScala shouldBe Set()

  test("oversized value fails IllegalArgumentException"):
    val graph = AmoebaTinkerGraph.open(aspen.newDatabase(_.copy(absoluteValueLimit = 1024)))
    val v = graph.addVertex()
    val e = the[IllegalArgumentException] thrownBy v.property("big", "x" * 2000)
    e.getCause.isInstanceOf[io.github.aspen_ddp.amoebagraph.error.PropertyValueTooLarge] shouldBe true
    e.getMessage shouldBe e.getCause.getMessage
    an[IllegalArgumentException] should be thrownBy graph.addVertex("big", "x" * 2000)

  test("removed vertex handle fails elementAlreadyRemoved"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "gone", "name", "a")
    graph.tx().commit()
    v.remove()
    // Removed in this transaction
    val e = the[IllegalStateException] thrownBy v.property[String]("name")
    e.getMessage shouldBe "Vertex with id gone was removed."
    graph.tx().commit()
    // Committed as removed
    an[IllegalStateException] should be thrownBy v.properties[AnyRef]()
    graph.vertices("gone").hasNext shouldBe false

  test("edges and vertices of a removed vertex fail elementAlreadyRemoved"):
    val graph = newGraph()
    val v = graph.addVertex(T.id, "gone")
    val other = graph.addVertex(T.id, "other")
    v.addEdge("e", other)
    graph.tx().commit()
    v.remove()
    // Removed in this transaction
    for direction <- List(Direction.OUT, Direction.IN, Direction.BOTH) do
      withClue(s"$direction: "):
        val e = the[IllegalStateException] thrownBy v.edges(direction).hasNext
        e.getMessage shouldBe "Vertex with id gone was removed."
        the[IllegalStateException].thrownBy(v.vertices(direction).hasNext).getMessage shouldBe
          "Vertex with id gone was removed."
    graph.tx().commit()
    // Committed as removed
    an[IllegalStateException] should be thrownBy v.edges(Direction.BOTH, "e").hasNext
    an[IllegalStateException] should be thrownBy v.vertices(Direction.OUT).hasNext
    // The other end's walks are unaffected
    other.edges(Direction.BOTH).hasNext shouldBe false

  test("vertices with no ids walks all"):
    val graph = newGraph()
    (1 to 50).foreach(i => graph.addVertex(T.id, java.lang.Long.valueOf(i.toLong)))
    graph.tx().commit()
    graph.vertices().asScala.map(_.id().asInstanceOf[java.lang.Long].longValue).toSet shouldBe (1L to 50L).toSet
    // Ids and vertices, absent ones skipped
    val two = graph.vertices(Integer.valueOf(2)).next()
    graph.vertices(Integer.valueOf(2), Integer.valueOf(3), Integer.valueOf(99)).asScala.map(_.id()).toList shouldBe
      List(java.lang.Long.valueOf(2L), java.lang.Long.valueOf(3L))
    graph.vertices(two, graph.vertices(Integer.valueOf(3)).next()).asScala.map(_.id()).toList shouldBe
      List(java.lang.Long.valueOf(2L), java.lang.Long.valueOf(3L))
    // A mix of elements and plain ids
    val e = the[IllegalArgumentException] thrownBy graph.vertices(two, Integer.valueOf(3))
    e.getMessage shouldBe AmoebaTinkerGraph.idArgsMustBeEitherIdOrElement()
      .getMessage

  test("verticesWithLabels walks its labels in turn"):
    val graph = newGraph()
    graph.addVertex(T.id, "a", T.label, "person")
    graph.addVertex(T.id, "b", T.label, "software")
    graph.addVertex(T.id, "c", T.label, "person")
    graph.addVertex(T.id, "d", T.label, "other")
    graph.tx().commit()
    graph.verticesWithLabels(Set("person", "software")).asScala.map(_.id()).toSet shouldBe Set("a", "b", "c")
    graph.verticesWithLabels(Set("none")).hasNext shouldBe false
