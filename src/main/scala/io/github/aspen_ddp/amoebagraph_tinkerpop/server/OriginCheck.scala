package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.netty.buffer.Unpooled
import io.netty.channel.{ChannelFutureListener, ChannelHandlerContext, ChannelInboundHandlerAdapter}
import io.netty.handler.codec.http.{DefaultFullHttpResponse, HttpHeaderNames, HttpHeaderValues, HttpRequest,
  HttpResponseStatus, HttpVersion}
import io.netty.util.{NetUtil, ReferenceCountUtil}

import java.net.{InetAddress, NetworkInterface, URI}
import java.nio.charset.StandardCharsets
import java.util.Locale
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Refuses, with 403 Forbidden and no upgrade, an HTTP request (the WebSocket handshake) whose `Origin` header is
  * present and not one of the server's own origins.
  *
  * A browser sends the `Origin` of the page with every WebSocket handshake, and a page cannot leave it out or change
  * it. Without this check any web page open in a browser that can reach the server (on loopback, a local one) could
  * open `ws://127.0.0.1:8182/gremlin` and read, change or delete the whole database, and a DNS-rebinding page the same
  * through a name of the attacker's. Clients that are not browsers send no `Origin` (gremlinpython) or the server's
  * own (the Java driver's Netty handshaker sends `http://<host it connected to>:<port>`), and pass.
  *
  * An origin is the server's own when it is `http`, `https`, `ws` or `wss`, with no user, path, query or fragment, its
  * port (given, or the scheme's default) is the server's port, and its host is one of `ownHosts` or an IPv4 loopback
  * address (127.0.0.0/8). A page with such an origin would have to be served by this server, which serves none. Host
  * names are compared as written, never resolved: resolving is what DNS rebinding exploits.
  */
final class OriginCheck(ownHosts: Set[String], port: Int) extends ChannelInboundHandlerAdapter:

  override def channelRead(ctx: ChannelHandlerContext, msg: AnyRef): Unit = msg match
    case request: HttpRequest =>
      val origin = request.headers().get(HttpHeaderNames.ORIGIN)
      if origin == null || OriginCheck.allowed(origin, ownHosts, port) then
        ctx.fireChannelRead(msg)
      else
        ReferenceCountUtil.release(msg)
        val body = Unpooled.copiedBuffer(s"Origin not allowed: $origin\n", StandardCharsets.UTF_8)
        val response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN, body)
        response.headers()
          .set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=UTF-8")
          .set(HttpHeaderNames.CONTENT_LENGTH, body.readableBytes())
          .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE)
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE)
    case _ => ctx.fireChannelRead(msg)

object OriginCheck:

  /** The host names and addresses, normalised by `normalise`, of a server listening on `host`: `localhost`, `::1`,
    * `host` itself unless it is a wildcard (`0.0.0.0`, `::`), every address of this machine's network interfaces, and
    * this machine's own name as `InetAddress.getLocalHost` gives it, plain and canonical (the name the Java driver
    * sends when given one of the machine's addresses: it connects by the address's reverse-resolved name)
    */
  def ownHosts(host: String): Set[String] =
    val configured = normalise(host)
    val wildcard = Set(normalise("0.0.0.0"), normalise("::"))
    val interfaces = Try(NetworkInterface.networkInterfaces().iterator().asScala
      .flatMap(_.inetAddresses().iterator().asScala).map(a => normalise(a.getHostAddress)).toSet).getOrElse(Set())
    val local = Try(InetAddress.getLocalHost).toOption.toList
      .flatMap(a => List(Try(a.getHostName), Try(a.getCanonicalHostName)).flatMap(_.toOption)).map(normalise)
    (Set(normalise("localhost"), normalise("::1")) ++ Option(configured).filterNot(wildcard) ++ interfaces ++ local)
      .filter(_.nonEmpty)

  /** Whether `origin` is one of a server's own: see `OriginCheck` */
  def allowed(origin: String, ownHosts: Set[String], port: Int): Boolean =
    Try(new URI(origin.trim)).toOption.exists: uri =>
      val scheme = Option(uri.getScheme).map(_.toLowerCase(Locale.ROOT))
      val defaultPort = scheme match
        case Some("http") | Some("ws")   => Some(80)
        case Some("https") | Some("wss") => Some(443)
        case _                           => None
      val bare = uri.getRawUserInfo == null && uri.getRawQuery == null && uri.getRawFragment == null &&
        (uri.getRawPath == null || uri.getRawPath.isEmpty || uri.getRawPath == "/")
      defaultPort.isDefined && bare && uri.getHost != null &&
        (if uri.getPort == -1 then defaultPort.get else uri.getPort) == port &&
        {
          val host = normalise(uri.getHost)
          ownHosts.contains(host) || isIpv4Loopback(host)
        }

  /** A host as compared: an IP address literal (IPv6 with or without brackets and a zone) in its one standard form, a
    * name in lower case without a trailing dot
    */
  def normalise(host: String): String =
    val bare = host.trim.stripPrefix("[").stripSuffix("]").takeWhile(_ != '%')
    if NetUtil.isValidIpV4Address(bare) || NetUtil.isValidIpV6Address(bare) then
      InetAddress.getByAddress(NetUtil.createByteArrayFromIpAddressString(bare)).getHostAddress
    else
      bare.toLowerCase(Locale.ROOT).stripSuffix(".")

  private def isIpv4Loopback(normalised: String): Boolean =
    NetUtil.isValidIpV4Address(normalised) && normalised.startsWith("127.")
