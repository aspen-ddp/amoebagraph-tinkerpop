package io.github.aspen_ddp.amoebagraph_tinkerpop.conformance

import io.github.aspen_ddp.amoebagraph.GraphDatabase
import io.github.aspen_ddp.amoebagraph_tinkerpop.*
import org.apache.commons.configuration2.Configuration
import org.apache.tinkerpop.gremlin.{AbstractGraphProvider, LoadGraphWith}
import org.apache.tinkerpop.gremlin.structure.{Element, Graph}

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/** TinkerPop's test suites' view of the provider, modelled on TinkerGraph's `TinkerGraphProvider`.
  *
  * A test graph is a database of `BlockingAspen.shared`, named in the configuration by the graph's name, test and test
  * method (`AmoebaGraphProvider.DatabaseKey`), so a test that closes its graph and opens it again from a fresh
  * configuration of the same names (`shouldPersistDataOnClose`) finds its data. `clear` forgets the database: the next
  * graph opened under those names is a new, empty database. Nothing is deleted.
  *
  * `gremlin.graph` names `AmoebaTestGraphs`, whose static `open(Configuration)` is what `GraphFactory.open` calls, so
  * tests opening graphs through `GraphFactory` get the same graphs as `openTestGraph`.
  */
class AmoebaGraphProvider extends AbstractGraphProvider:

  override def getBaseConfiguration(graphName: String, test: Class[?], testMethodName: String,
                                    loadGraphWith: LoadGraphWith.GraphData): java.util.Map[String, AnyRef] =
    Map[String, AnyRef](
      Graph.GRAPH -> classOf[AmoebaTestGraphs].getName,
      AmoebaGraphProvider.DatabaseKey -> s"$graphName/${test.getName}/$testMethodName",
    ).asJava

  override def clear(graph: Graph, configuration: Configuration): Unit =
    if graph != null then
      graph.close()
    if configuration != null then
      AmoebaTestGraphs.forget(configuration)

  override def getImplementations: java.util.Set[Class[?]] =
    Set[Class[?]](classOf[AmoebaTinkerGraph], classOf[AmoebaVertex], classOf[AmoebaEdge],
      classOf[AmoebaVertexProperty[?]], classOf[AmoebaProperty[?]]).asJava

  /** Reads one of TinkerPop's toy graphs into `graph`, as `loadGraphData` does for a test's `@LoadGraphWith` */
  def load(graph: Graph, data: LoadGraphWith.GraphData): Unit = readIntoGraph(graph, data.location())

  /** The suites' ids are numbers or numeric strings: as `Long`, as TinkerGraph's `LONG` id manager converts them */
  override def convertId(id: AnyRef, c: Class[? <: Element]): AnyRef = id match
    case n: java.lang.Number => java.lang.Long.valueOf(n.longValue)
    case s: String if s.toLongOption.isDefined => java.lang.Long.valueOf(s.toLong)
    case other => other

object AmoebaGraphProvider:
  /** The name under which a test graph's database is kept */
  val DatabaseKey = "amoebagraph.test-graph"

/** The suites' `gremlin.graph`: a graph over the database of the configuration's names, created when there is none */
class AmoebaTestGraphs

object AmoebaTestGraphs:
  private val databases = new ConcurrentHashMap[String, GraphDatabase]()

  private def name(conf: Configuration): String = conf.getString(AmoebaGraphProvider.DatabaseKey)

  def open(conf: Configuration): Graph =
    val db = databases.computeIfAbsent(name(conf), _ => BlockingAspen.shared.newDatabase())
    AmoebaTinkerGraph.open(db, conf)

  /** The next graph opened under the configuration's names is a new database */
  def forget(conf: Configuration): Unit =
    val n = name(conf)
    if n != null then
      databases.remove(n)
