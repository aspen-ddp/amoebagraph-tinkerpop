package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import org.apache.tinkerpop.gremlin.groovy.jsr223.dsl.credential.CredentialGraphTokens.{PROPERTY_PASSWORD, PROPERTY_USERNAME}
import org.apache.tinkerpop.gremlin.server.auth.{AuthenticatedUser, AuthenticationException, Authenticator}

import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.util as ju

/** Gremlin Server's authenticator, checking logins against the database's users (`UserRefresh.current`).
  *
  * Gremlin Server makes it by its class name (`Settings.authentication.authenticator`) and hands it its `UserRefresh`
  * under `"users"` in `authentication.config`. It answers SASL PLAIN, the only mechanism Gremlin's WebSocket
  * authentication handler uses. A check hashes the password (PBKDF2, slow by design): the channelizer runs the
  * authentication handler off the event loops. Every refusal has the same message, and is logged at info.
  */
class AmoebaAuthenticator extends Authenticator:
  @volatile private var users: UserRefresh = null

  override def requireAuthentication(): Boolean = true

  override def setup(config: ju.Map[String, AnyRef]): Unit =
    val supplied = if config == null then null else config.get(AmoebaAuthenticator.UsersKey)
    supplied match
      case refresh: UserRefresh => users = refresh
      case _ =>
        throw new IllegalArgumentException(
          s"${classOf[AmoebaAuthenticator].getName} needs a UserRefresh under '${AmoebaAuthenticator.UsersKey}' in " +
            "authentication.config")

  override def newSaslNegotiator(remoteAddress: InetAddress): Authenticator.SaslNegotiator =
    new PlainNegotiator(addressOf(remoteAddress))

  override def authenticate(credentials: ju.Map[String, String]): AuthenticatedUser =
    login(credentials.get(PROPERTY_USERNAME), credentials.get(PROPERTY_PASSWORD), "an unknown address")

  /** The user `name` if its password is `password`; otherwise refused */
  private def login(name: String, password: String, address: String): AuthenticatedUser =
    if name != null && password != null && users.current.check(name, password) then
      new AuthenticatedUser(name)
    else
      refuse(Option(name).getOrElse(""), address)

  private def refuse(name: String, address: String): Nothing =
    scribe.info(s"refused login '${AmoebaAuthenticator.printable(name)}' from $address")
    throw new AuthenticationException(AmoebaAuthenticator.Refusal)

  private def addressOf(address: InetAddress): String =
    if address == null then "an unknown address" else address.getHostAddress

  /** SASL PLAIN (RFC 4616): one message, `authzid NUL authcid NUL password` in UTF-8, answered with nothing */
  private final class PlainNegotiator(address: String) extends Authenticator.SaslNegotiator:
    private var user: Option[AuthenticatedUser] = None

    override def evaluateResponse(clientResponse: Array[Byte]): Array[Byte] =
      AmoebaAuthenticator.decodePlain(clientResponse) match
        case Some((authzid, name, password)) if authzid.isEmpty || authzid == name =>
          user = Some(login(name, password, address))
        case Some((_, name, _)) => refuse(name, address)
        case None => refuse("", address)
      null

    override def isComplete: Boolean = user.isDefined

    override def getAuthenticatedUser: AuthenticatedUser =
      user.getOrElse(throw new AuthenticationException(AmoebaAuthenticator.Refusal))

object AmoebaAuthenticator:
  /** The key of the `UserRefresh` in `authentication.config` */
  val UsersKey = "users"

  /** Every refusal's message: it does not tell an unknown name from a wrong password */
  val Refusal = "Username and/or password are incorrect"

  /** The longest part of a refused name logged */
  private val LoggedNameChars = 256

  /** The authorization id, name and password of a SASL PLAIN message: exactly three parts of valid UTF-8 */
  private def decodePlain(message: Array[Byte]): Option[(String, String, String)] =
    val parts = split(message)
    if parts.length != 3 then
      None
    else
      try
        val List(authzid, name, password) = parts.map(utf8).toList: @unchecked
        Some((authzid, name, password))
      catch case _: CharacterCodingException => None

  private def split(message: Array[Byte]): Array[Array[Byte]] =
    val parts = Array.newBuilder[Array[Byte]]
    var start = 0
    for i <- message.indices if message(i) == 0 do
      parts += message.slice(start, i)
      start = i + 1
    parts += message.slice(start, message.length)
    parts.result()

  private def utf8(bytes: Array[Byte]): String =
    StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(bytes))
      .toString

  /** `name` as logged: control characters escaped, and cut to `LoggedNameChars`, so a client cannot forge log lines */
  private[server] def printable(name: String): String =
    val shown = name.take(LoggedNameChars).flatMap: c =>
      if Character.isISOControl(c) then f"\\u${c.toInt}%04x" else c.toString
    if name.length > LoggedNameChars then s"$shown..." else shown
