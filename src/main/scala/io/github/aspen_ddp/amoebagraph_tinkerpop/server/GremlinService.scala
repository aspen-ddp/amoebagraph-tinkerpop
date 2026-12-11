package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import org.apache.tinkerpop.gremlin.server.{GremlinServer, Settings}
import org.apache.tinkerpop.gremlin.structure.Graph
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1

import java.util as ju
import scala.concurrent.duration.*

/** Gremlin Server configured in code: no YAML, no graphs file, and nothing evaluated by Groovy (`GremlinLangOnly`) */
object GremlinService:

  /** @param host the address to listen on. There is no authentication: loopback, the default, keeps out other hosts, not
    *   other users and processes of this one
    * @param workers Gremlin Server's worker pool (`gremlinPool`). Every request blocks its worker on Aspen I/O
    * @param evaluationTimeout the longest a request may run
    */
  final case class Options(host: String = "127.0.0.1", port: Int = 8182, workers: Int = 256,
                           evaluationTimeout: FiniteDuration = 10.minutes)

  /** The name `graph` is served under */
  val GraphName = "graph"

  /** The name of `graph`'s traversal source */
  val TraversalSourceName = "g"

  /** Starts Gremlin Server serving `graph` as "graph", with traversal source "g". Blocks until it listens */
  def start(graph: Graph, options: Options): GremlinServer =
    val server = new GremlinServer(settings(options))
    val executor = server.start().join()
    // Registered once the server listens: a request arriving in between fails "traversal source not found"
    val graphs = executor.getGraphManager
    graphs.putGraph(GraphName, graph)
    graphs.putTraversalSource(TraversalSourceName, new ServedTraversalSource(graph))
    server

  private def settings(options: Options): Settings =
    val s = new Settings()
    s.host = options.host
    s.port = options.port
    s.gremlinPool = options.workers
    s.evaluationTimeout = options.evaluationTimeout.toMillis
    s.graphs = new ju.HashMap()
    // Replaces the default gremlin-groovy entry. gremlin-lang parses Gremlin strings without running arbitrary code
    s.scriptEngines = new ju.HashMap()
    s.scriptEngines.put(GremlinLangOnly.Language, new Settings.ScriptEngineSettings())
    // gremlin-groovy is still found on the class path: the channelizer refuses what would reach it
    s.channelizer = classOf[GremlinLangOnlyChannelizer].getName
    val graphBinary = new Settings.SerializerSettings()
    graphBinary.className = classOf[GraphBinaryMessageSerializerV1].getName
    graphBinary.config = new ju.HashMap()
    s.serializers = ju.List.of(graphBinary)
    s
