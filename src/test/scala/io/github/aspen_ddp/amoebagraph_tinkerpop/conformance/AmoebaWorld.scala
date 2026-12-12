package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance

import io.cucumber.java.Scenario
import io.github.aspen_ddp.amoebagraph_tinkerpop.*
import org.apache.commons.configuration2.BaseConfiguration
import org.apache.tinkerpop.gremlin.LoadGraphWith.GraphData
import org.apache.tinkerpop.gremlin.features.World
import org.apache.tinkerpop.gremlin.structure.io.Storage
import org.apache.tinkerpop.gremlin.structure.io.graphml.GraphMLResourceAccess
import org.apache.tinkerpop.gremlin.structure.io.graphson.GraphSONResourceAccess
import org.apache.tinkerpop.gremlin.structure.io.gryo.GryoResourceAccess
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.structure.Element
import org.apache.tinkerpop.gremlin.util.TestSupport
import org.junit.AssumptionViolatedException

import java.util.UUID
import scala.collection.concurrent.TrieMap

/** The process feature tests' graphs, modelled on TinkerGraph's `TinkerWorld`.
  *
  * Each toy graph is a database of `BlockingAspen.shared`, loaded once per JVM through `AmoebaGraphProvider.load`, which
  * the scenarios only read. An empty graph is a new database for each scenario. Guice makes one world per scenario, so
  * the loaded graphs are kept in a companion's map (`toyGraphs`). A subclass prepares the graphs further through
  * `toyGraphLoaded` and `emptyGraphCreated`, and keeps its toy graphs in a map of its own.
  */
class AmoebaWorld extends World:
  private var empty: Option[AmoebaTinkerGraph] = None

  /** The toy graphs of this world's scenarios, loaded once per JVM */
  protected def toyGraphs: TrieMap[GraphData, AmoebaTinkerGraph] = AmoebaWorld.graphs

  /** Called once on a toy graph just loaded, before any scenario reads it */
  protected def toyGraphLoaded(graph: AmoebaTinkerGraph): Unit = ()

  /** Called on a scenario's empty graph just created, before the scenario writes it */
  protected def emptyGraphCreated(graph: AmoebaTinkerGraph): Unit = ()

  override def getGraphTraversalSource(graphData: GraphData): GraphTraversalSource =
    if graphData == null then
      val graph = AmoebaTinkerGraph.open(BlockingAspen.shared.newDatabase(), new BaseConfiguration)
      empty = Some(graph)
      emptyGraphCreated(graph)
      graph.traversal()
    else
      AmoebaWorld.loaded(toyGraphs, graphData, toyGraphLoaded).traversal()

  override def beforeEachScenario(scenario: Scenario): Unit =
    AmoebaWorld.Skipped.get(scenario.getName).foreach: reason =>
      throw new AssumptionViolatedException(s"Skipped for AmoebaGraph: $reason")

  /** Ends this thread's transactions: the toy graphs' read-only ones (a commit without writes is dropped) and the empty
    * graph's
    */
  override def afterEachScenario(): Unit =
    toyGraphs.values.foreach(g => if g.tx().isOpen then g.tx().rollback())
    empty.foreach(_.close())
    empty = None

  /** `g.io("data/<name>.<ext>")` names a file of TinkerPop's source tree; the same data is in gremlin-test's resources
    * (Gryo and GraphSON as their v3 files), copied out under this project's `target` as `readIntoGraph` copies its
    * files (TinkerPop's `TestFiles` would copy them under the working directory, in a directory named `file:`)
    */
  override def changePathToDataFile(path: String): String =
    val file = path.substring(path.lastIndexOf('/') + 1)
    val dot = file.lastIndexOf('.')
    val (name, ext) = (file.substring(0, dot), file.substring(dot + 1))
    val resource = ext match
      case "kryo" => Some(classOf[GryoResourceAccess] -> s"$name-v3.kryo")
      case "json" => Some(classOf[GraphSONResourceAccess] -> s"$name-v3.json")
      case "xml" => Some(classOf[GraphMLResourceAccess] -> file)
      case _ => None
    resource match
      case Some((access, resourceName)) =>
        Storage.toPath(TestSupport.generateTempFileFromResource(classOf[AmoebaWorld], access, resourceName, "", false))
      case None => path

  /** Ids as the grammar reads them back: a `Long` as a long literal, a `String` quoted, a `UUID` as `UUID("…")` */
  override def convertIdToScript(id: AnyRef, `type`: Class[? <: Element]): String = id match
    case l: java.lang.Long => s"${l}L"
    case s: String => "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    case u: UUID => s"UUID(\"$u\")"
    case other => other.toString

object AmoebaWorld:
  private val provider = new AmoebaGraphProvider
  private val graphs = TrieMap.empty[GraphData, AmoebaTinkerGraph]

  private def loaded(graphs: TrieMap[GraphData, AmoebaTinkerGraph], data: GraphData,
                     prepare: AmoebaTinkerGraph => Unit): AmoebaTinkerGraph = synchronized:
    graphs.getOrElseUpdate(data, {
      val graph = AmoebaTinkerGraph.open(BlockingAspen.shared.newDatabase(), new BaseConfiguration)
      provider.load(graph, data)
      prepare(graph)
      graph
    })

  /** Scenarios skipped, by name, each with its reason (docs/Design.md, "Conformance") */
  val Skipped: Map[String, String] = Map(
    "g_V_playlist_paths" ->
      "assumes TinkerGraph's insertion order of edges: the seeded shuffle then picks another path",
    "g_VX1_2_3X_repeatXboth_barrierX_emit_timesX2X_path" ->
      "assumes TinkerGraph's insertion order of edges (an ordered result)",
    "g_addV_propertyXid_1X" ->
      "needs design decision: looks the vertex of id 1 up by the string \"1\" (an id keeps its type)",
  )
