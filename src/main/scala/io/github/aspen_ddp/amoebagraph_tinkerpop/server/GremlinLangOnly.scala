package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.netty.channel.{ChannelHandlerContext, ChannelInboundHandlerAdapter}
import io.netty.channel.socket.SocketChannel
import org.apache.tinkerpop.gremlin.process.traversal.Bytecode
import org.apache.tinkerpop.gremlin.process.traversal.util.BytecodeHelper
import org.apache.tinkerpop.gremlin.server.channel.WebSocketChannelizer
import org.apache.tinkerpop.gremlin.server.util.ServerGremlinExecutor
import org.apache.tinkerpop.gremlin.util.Tokens
import org.apache.tinkerpop.gremlin.util.message.{RequestMessage, ResponseMessage, ResponseStatusCode}

/** Refuses every request Gremlin Server would hand to a script engine other than gremlin-lang.
  *
  * Naming only gremlin-lang in `Settings.scriptEngines` is not enough: Gremlin Server's script engine manager finds
  * gremlin-groovy on the class path (where Gremlin Server needs it) and evaluates with it a script of that language,
  * a script of no language (the default is gremlin-groovy), and the lambdas of a traversal. Each of those runs arbitrary
  * code, so each is answered `REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS` before it reaches the server's op processors:
  *
  *  - an `eval` (a script, sessionless or in a session) whose language is not `gremlin-lang`;
  *  - a `bytecode` request (a traversal) holding a lambda.
  */
final class GremlinLangOnly extends ChannelInboundHandlerAdapter:

  override def channelRead(ctx: ChannelHandlerContext, msg: AnyRef): Unit = msg match
    case request: RequestMessage =>
      GremlinLangOnly.refusal(request) match
        case Some(reason) =>
          ctx.writeAndFlush(ResponseMessage.build(request)
            .code(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS)
            .statusMessage(reason)
            .create())
        case None => ctx.fireChannelRead(msg)
    case _ => ctx.fireChannelRead(msg)

object GremlinLangOnly:
  val Language = "gremlin-lang"

  /** Why `request` is refused, if it is */
  def refusal(request: RequestMessage): Option[String] =
    if request.getOp == Tokens.OPS_EVAL then
      val language = request.getArgs.get(Tokens.ARGS_LANGUAGE)
      if language == Language then
        None
      else
        val named = if language == null then "no language (Gremlin Server's default, gremlin-groovy)" else s"$language"
        Some(s"Only $Language scripts are evaluated; this script is of $named")
    else if request.getOp == Tokens.OPS_BYTECODE then
      request.getArgs.get(Tokens.ARGS_GREMLIN) match
        case bytecode: Bytecode if BytecodeHelper.getLambdaLanguage(bytecode).isPresent =>
          Some("Lambdas are not evaluated: they would run as scripts")
        case _ => None
    else
      None

/** Gremlin Server's WebSocket channelizer with `OriginCheck` before the WebSocket handshake and `GremlinLangOnly`
  * before the op processors. Gremlin Server makes it by its class name (`Settings.channelizer`)
  */
class GremlinLangOnlyChannelizer extends WebSocketChannelizer:
  // The server's own hosts, found by init on the thread starting the server: finding them may wait on DNS (the
  // machine's canonical name), which must not stall an event loop at the first connection
  @volatile private var ownHosts: Set[String] = Set()

  override def init(executor: ServerGremlinExecutor): Unit =
    super.init(executor)
    ownHosts = OriginCheck.ownHosts(settings.host)

  override def initChannel(ch: SocketChannel): Unit =
    super.initChannel(ch)
    // "http-aggregator" (WebSocketChannelizer's) hands whole HTTP requests on, the handshake first among them
    ch.pipeline().addAfter("http-aggregator", "origin-check", new OriginCheck(ownHosts, settings.port))
    // "op-selector" (AbstractChannelizer.PIPELINE_OP_SELECTOR, protected) hands requests to the op processors
    ch.pipeline().addBefore("op-selector", "gremlin-lang-only", new GremlinLangOnly)
