package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.tinkerpop.gremlin.structure.{Edge, Property, T, Vertex, VertexProperty}
import org.apache.tinkerpop.gremlin.structure.io.graphson.{GraphSONMapper, GraphSONVersion}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Pins build.sbt's `-Xmixin-force-forwarders:false`. Without it Scala 3 gives each element class a forwarder for the
  * Java default methods it inherits, listing their interfaces (`Property`, `Element`) before the one it extends, and
  * Jackson, choosing a GraphSON serializer by the first interface it knows, writes a vertex property as a plain
  * property: no id, no label
  */
class ElementInterfacesSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll:

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  test("each element class lists exactly its one TinkerPop interface"):
    classOf[AmoebaVertex].getInterfaces.toSeq shouldBe Seq(classOf[Vertex])
    classOf[AmoebaEdge].getInterfaces.toSeq shouldBe Seq(classOf[Edge])
    classOf[AmoebaVertexProperty[?]].getInterfaces.toSeq shouldBe Seq(classOf[VertexProperty[?]])
    classOf[AmoebaProperty[?]].getInterfaces.toSeq shouldBe Seq(classOf[Property[?]])

  test("a vertex property round trips through GraphSON v3 with its id and label"):
    val graph = AmoebaTinkerGraph.open(aspen.newDatabase())
    val v = graph.addVertex(T.id, java.lang.Long.valueOf(1L), "name", "marko")
    val vp = v.property[String]("name")
    val mapper = GraphSONMapper.build().version(GraphSONVersion.V3_0).create().createMapper()
    val json = mapper.writeValueAsString(vp)
    json should include("\"label\":\"name\"")
    val read = mapper.readValue(json, classOf[VertexProperty[?]])
    read.id() shouldBe vp.id()
    read.label() shouldBe "name"
    read.value() shouldBe "marko"
    graph.tx().rollback()
