package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import org.apache.tinkerpop.gremlin.server.{GremlinServer, Settings}
import org.apache.tinkerpop.gremlin.structure.Graph
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1

import java.util as ju
import scala.concurrent.duration.*

/** What secures a server: its TLS, and the users that logins are checked against */
final case class Security(tls: LoadedTls, users: UserRefresh)

/** Gremlin Server configured in code: no YAML, no graphs file, and nothing evaluated by Groovy (`GremlinLangOnly`) */
object GremlinService:

  /** @param host the address to listen on. Without `Security` there is no authentication: loopback, the default, keeps
    *   out other hosts, not other users and processes of this one
    * @param workers Gremlin Server's worker pool (`gremlinPool`). Every request blocks its worker on Aspen I/O
    * @param evaluationTimeout the longest a request may run
    * @param tls where the server's certificate comes from. `start` does not read it: its `Security` carries the TLS
    *   loaded from it
    * @param userRefresh how often the users that logins are checked against are read again
    */
  final case class Options(host: String = "127.0.0.1", port: Int = 8182, workers: Int = 256,
                           evaluationTimeout: FiniteDuration = 10.minutes, tls: TlsSetting = TlsSetting.Off,
                           userRefresh: FiniteDuration = 10.seconds)

  /** The name `graph` is served under */
  val GraphName = "graph"

  /** The name of `graph`'s traversal source */
  val TraversalSourceName = "g"

  /** Starts Gremlin Server serving `graph` as "graph", with traversal source "g". Blocks until it listens. With
    * `security`, connections are TLS only and every client logs in as one of `security.users`. With `security = None`
    * it starts an open server on whatever host `options` gives: the rule that an open server listens on loopback only
    * is enforced by `serve` (`Main`), not here
    */
  def start(graph: Graph, options: Options, security: Option[Security] = None): GremlinServer =
    val server = new GremlinServer(settings(options, security))
    val executor = server.start().join()
    // Registered once the server listens: a request arriving in between fails "traversal source not found"
    val graphs = executor.getGraphManager
    graphs.putGraph(GraphName, graph)
    graphs.putTraversalSource(TraversalSourceName, new ServedTraversalSource(graph))
    server

  private def settings(options: Options, security: Option[Security]): Settings =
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
    for sec <- security do
      s.ssl = new Settings.SslSettings()
      s.ssl.enabled = true
      s.ssl.overrideSslContext(sec.tls.context)
      s.authentication.authenticator = classOf[AmoebaAuthenticator].getName
      s.authentication.config = ju.Map.of[String, AnyRef](AmoebaAuthenticator.UsersKey, sec.users)
    s
