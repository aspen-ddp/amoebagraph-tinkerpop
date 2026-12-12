package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance

import io.github.aspen_ddp.amoebagraph.IndexedElement
import io.github.aspen_ddp.amoebagraph_tinkerpop.*
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.Blocking
import io.github.aspen_ddp.amoebagraph_tinkerpop.strategy.IndexPlan
import org.apache.tinkerpop.gremlin.LoadGraphWith.GraphData
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalMetrics
import org.apache.tinkerpop.gremlin.structure.Element

import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*

/** `AmoebaWorld` with property indexes declared, for `AmoebaIndexedFeatureTest`: no scenario's result may depend on
  * whether an index exists (docs/Design.md, "Property indexes").
  *
  * Each toy graph, once loaded, gets a non-unique index on every (label, key) its vertices and edges hold, and the
  * world waits for all to be `Ready`. Each empty graph gets, before its scenario writes it, the indexes of
  * `AmoebaIndexedWorld.EmptyGraphIndexes`. Its toy graphs are databases of their own, apart from `AmoebaWorld`'s.
  */
class AmoebaIndexedWorld extends AmoebaWorld:
  override protected def toyGraphs: TrieMap[GraphData, AmoebaTinkerGraph] = AmoebaIndexedWorld.graphs

  override protected def toyGraphLoaded(graph: AmoebaTinkerGraph): Unit =
    def held(elements: java.util.Iterator[? <: Element]): Set[(String, String)] =
      elements.asScala.flatMap(e => e.keys().asScala.map(k => e.label -> k)).toSet
    val vertexPairs = held(graph.vertices())
    val edgePairs = held(graph.edges())
    graph.tx().rollback()
    AmoebaIndexedWorld.declare(graph,
      vertexPairs.toVector.map((l, k) => (l, k, IndexedElement.Vertex)) ++
        edgePairs.toVector.map((l, k) => (l, k, IndexedElement.Edge)))

  override protected def emptyGraphCreated(graph: AmoebaTinkerGraph): Unit =
    AmoebaIndexedWorld.declare(graph, AmoebaIndexedWorld.EmptyGraphIndexes)

object AmoebaIndexedWorld:
  private val graphs = TrieMap.empty[GraphData, AmoebaTinkerGraph]

  /** The (label, key) pairs the feature files write into the empty graph, as read from the scenarios of
    * `gremlin-test` 3.8.2 that start from it (the `addV`/`addE` labels and the `property` keys following them): all
    * written by more than a few scenarios, and some value types beyond the toy graphs' (the `data` vertices' numbers,
    * UUIDs and collections, `event`'s datetimes)
    */
  val EmptyGraphIndexes: Vector[(String, String, IndexedElement)] =
    val vertex = Vector(
      "person" -> "name", "person" -> "age", "person" -> "_partition", "person" -> "birthday",
      "software" -> "name", "software" -> "lang",
      "data" -> "int", "data" -> "long", "data" -> "float", "data" -> "double", "data" -> "uuid", "data" -> "name",
      "data" -> "list", "data" -> "set", "data" -> "map",
      "animal" -> "name", "animal" -> "age",
      "event" -> "datetime",
    )
    val edge = Vector(
      "knows" -> "weight", "knows" -> "_partition", "knows" -> "created",
      "created" -> "weight",
      "self" -> "weight", "self" -> "a",
    )
    vertex.map((l, k) => (l, k, IndexedElement.Vertex)) ++ edge.map((l, k) => (l, k, IndexedElement.Edge))

  /** Declares a non-unique index on each (label, key, element), then waits for every one to be `Ready` */
  private def declare(graph: AmoebaTinkerGraph, indexes: Vector[(String, String, IndexedElement)]): Unit =
    indexes.foreach((label, key, element) => Blocking.await(graph.db.declareIndex(label, key, false, element)))
    indexes.foreach((label, key, element) => BlockingAspen.shared.awaitIndex(graph.db, label, key, element))

  @volatile private var lookupsAtStart = 0L

  /** Notes the index lookups started so far, before the run */
  def startCounting(): Unit = lookupsAtStart = IndexPlan.lookups.get

  /** Fails unless the run's scenarios started index lookups, and unless the indexed modern graph answers a vertex and
    * an edge `has()` from its indexes, so the run cannot pass without using indexes
    */
  def assertIndexesUsed(): Unit =
    val lookups = IndexPlan.lookups.get - lookupsAtStart
    if lookups <= 0 then
      throw new AssertionError("The indexed feature run started no index lookups")
    graphs.get(GraphData.MODERN).foreach: graph =>
      try
        val g = graph.traversal()
        def plan(t: org.apache.tinkerpop.gremlin.process.traversal.Traversal[?, ?]): String =
          t.profile().next().asInstanceOf[TraversalMetrics].getMetrics(0).getAnnotation("amoebagraph").toString
        val vertexPlan = plan(g.V().has("person", "name", "marko"))
        val edgePlan = plan(g.E().has("knows", "weight", 0.5))
        if !vertexPlan.contains("person: index name") || !edgePlan.contains("knows: index weight") then
          throw new AssertionError(s"The indexed modern graph does not use its indexes: $vertexPlan / $edgePlan")
      finally graph.tx().rollback()
