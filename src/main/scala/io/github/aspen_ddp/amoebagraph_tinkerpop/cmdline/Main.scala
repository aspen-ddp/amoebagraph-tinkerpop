package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph.{GraphDatabase, UserSnapshot}
import io.github.aspen_ddp.amoebagraph.error.NoSuchDatabase
import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.ErrorText.oneLine
import io.github.aspen_ddp.amoebagraph_tinkerpop.server.{GremlinService, LoadedTls, Security, ServerTls, TlsError,
  TlsSetting, UserRefresh}
import io.github.aspen_ddp.aspen.client.AspenClient
import io.github.aspen_ddp.aspen.cmdline.{ClientSession, Command, CommandLineProgram}
import io.github.aspen_ddp.aspen.cmdline.ClientSession.createAspenClient
import io.github.aspen_ddp.aspen.cmdline.CommandSupport.{configureLogging, list_entries}
import io.netty.util.NetUtil
import org.apache.tinkerpop.gremlin.server.GremlinServer
import scopt.OptionDef

import java.util.concurrent.TimeoutException
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import scala.util.{Failure, Success}

/** The `amoebagraph-gremlin` command line program, run by the launcher of the same name */
object Main extends CommandLineProgram[TinkerpopArgs]("amoebagraph-gremlin"):

  def emptyArgs: TinkerpopArgs = TinkerpopArgs()

  /** How long `serve` waits for the database to load */
  val LoadTimeout: FiniteDuration = 10.seconds

  private def serveArgs(p: ArgParser): List[OptionDef[?, TinkerpopArgs]] =
    import p.*
    val defaults = GremlinService.Options()
    List(
      clientConfigArg(p),
      bootstrapHostOption(p),

      networkCacheDirOption(p,
        "Directory in which to cache network lookups across restarts. It must not be shared by two processes"),

      opt[String]("host").valueName("<address>").
        text(s"Address to listen on. Any but a loopback address (localhost, 127.0.0.0/8, ::1) needs TLS, and with " +
          s"it clients log in as users of the database. Default: ${defaults.host}").
        action((x, c) => c.copy(server = c.server.copy(host = x))).
        validate(x => if x.nonEmpty then success else failure("--host must not be empty")),

      opt[Int]("port").valueName("<port>").
        text(s"Port to listen on. Default: ${defaults.port}").
        action((x, c) => c.copy(server = c.server.copy(port = x))).
        validate(x => if x >= 1 && x <= 65535 then success else failure(s"--port $x is not between 1 and 65535")),

      opt[Int]("workers").valueName("<count>").
        text(s"Gremlin Server's worker threads. Each request holds one for its whole Aspen I/O. " +
          s"Default: ${defaults.workers}").
        action((x, c) => c.copy(server = c.server.copy(workers = x))).
        validate(x => if x >= 1 then success else failure("--workers must be at least 1")),

      opt[FiniteDuration]("evaluation-timeout").valueName("<duration>").
        text(s"Longest a request may run, such as 30s or 10m. Default: ${defaults.evaluationTimeout.toMinutes}m").
        action((x, c) => c.copy(server = c.server.copy(evaluationTimeout = x))).
        validate(x => if x > Duration.Zero then success else failure("--evaluation-timeout must be positive")),

      opt[os.Path]("tls-cert").valueName("<file>").
        text("TLS: the PEM certificate chain, leaf first (Let's Encrypt's fullchain.pem). Needs --tls-key. " +
          "Clients then log in as users of the database. Read at start: a renewed certificate takes effect on restart").
        action((x, c) => c.withTls(c.tls.copy(cert = Some(x)))),

      opt[os.Path]("tls-key").valueName("<file>").
        text("TLS: the certificate's private key, PEM, PKCS#8, unencrypted (Let's Encrypt's privkey.pem). " +
          "Needs --tls-cert").
        action((x, c) => c.withTls(c.tls.copy(key = Some(x)))),

      opt[os.Path]("tls-dir").valueName("<dir>").
        text("TLS with a self-signed certificate: the directory of its cert.pem and key.pem, generated at the first " +
          "start and reused after. Clients then log in as users of the database. Excludes --tls-cert and --tls-key").
        action((x, c) => c.withTls(c.tls.copy(dir = Some(x)))),

      opt[String]("tls-name").valueName("<name>").unbounded().
        text("A DNS name or IP address clients reach the server by, added to a certificate generated in --tls-dir. " +
          "Repeatable. Needs --tls-dir").
        action((x, c) => c.withTls(c.tls.copy(names = c.tls.names :+ x))),

      arg[String]("<database-name>").
        text("Name of the database to serve. It must already exist; create one with amoebagraph create").
        action((x, c) => c.copy(name = x)).
        validate(x => if x.nonEmpty then success else failure("Database name must not be empty")),
    )

  /** The combinations of `serve`'s options the parser refuses */
  override protected def checkArgs(args: TinkerpopArgs): Either[String, Unit] =
    val tls = args.tls
    if tls.dir.isDefined && (tls.cert.isDefined || tls.key.isDefined) then
      Left("--tls-dir excludes --tls-cert and --tls-key")
    else if tls.cert.isDefined && tls.key.isEmpty then
      Left("--tls-cert needs --tls-key")
    else if tls.key.isDefined && tls.cert.isEmpty then
      Left("--tls-key needs --tls-cert")
    else if tls.names.nonEmpty && tls.dir.isEmpty then
      Left("--tls-name needs --tls-dir")
    else if args.server.tls == TlsSetting.Off && !isLoopback(args.server.host) then
      Left(s"--host ${args.server.host} is not a loopback address: give --tls-cert and --tls-key, or --tls-dir")
    else
      Right(())

  /** Whether `host` is a loopback address: `localhost` in any case, an IPv4 literal in 127.0.0.0/8, or an IPv6 literal
    * equal to `::1`. No name is resolved: any other name, and the wildcards `0.0.0.0` and `::`, are not loopback.
    */
  def isLoopback(host: String): Boolean =
    host.equalsIgnoreCase("localhost") ||
      Option(NetUtil.createByteArrayFromIpAddressString(host)).exists: bytes =>
        if bytes.length == 4 then
          bytes(0) == 127
        else
          bytes.sameElements(Array.fill[Byte](15)(0) :+ 1.toByte)

  val Commands: List[Command[TinkerpopArgs]] = List(
    Command("serve", "Serves an AmoebaGraph database with Gremlin Server", serveArgs, c => serve(c.session, c)),
    Command("list", "Lists all AmoebaGraph databases", configOnlyArgs,
      c => list_entries(c.session, "Databases", _.listRegisteredIds(GraphDatabase.RegistryNamespace), identity)),
  )

  /** Serves `args.name` until the process is killed (crash-only: there is no clean shutdown) */
  def serve(session: ClientSession, args: TinkerpopArgs): Int =
    configureLogging()

    val (client, network, _) = createAspenClient(session, args.client.networkCacheDir, GraphDatabase.typeFactories)

    network.startIoThread(client)

    startServing(client, args.name, args.server) match
      case Left(code) => code
      case Right(_) =>
        // Every thread of the server and of Aspen is a daemon thread: blocking the main thread keeps the process up
        Thread.currentThread.join()
        0 // unreachable

  /** Loads the database `name` (never creates it: a mistyped name fails rather than serving an empty new database),
    * reads its users, and starts Gremlin Server on it, printing the `announcement`. Served open (`options.tls` is
    * `Off`) the database must have no users; secured, it must have some, which logins are checked against. On failure
    * (the database absent, or it or its users not read within `loadTimeout`, the wrong mode for its users, a TLS
    * setting that cannot be used, the server not started), prints a one-line error and yields the exit code
    */
  def startServing(client: AspenClient, name: String, options: GremlinService.Options,
                   loadTimeout: FiniteDuration = LoadTimeout): Either[Int, GremlinServer] =
    for
      db <- load(client, name, loadTimeout)
      users <- readUsers(db, name, loadTimeout)
      security <- security(db, name, users, options)
      server <- start(db, options, security)
    yield
      security.foreach(_.users.start())
      announcement(options.host, options.port, name, security.map(_.tls)).foreach(println)
      server

  private def failed(message: String): Left[Int, Nothing] =
    println(message)
    Left(1)

  private def load(client: AspenClient, name: String, loadTimeout: FiniteDuration): Either[Int, GraphDatabase] =
    val loaded =
      try Await.ready(GraphDatabase.load(client, name), loadTimeout).value.get
      catch case _: TimeoutException => Failure(new TimeoutException())
    loaded match
      case Success(db) => Right(db)
      case Failure(_: TimeoutException) => failed(s"Error: database '$name' did not load within $loadTimeout")
      case Failure(_: NoSuchDatabase) => failed(s"Error: database '$name' not found")
      case Failure(err) => failed(s"Error loading database '$name': ${oneLine(err)}")

  private def readUsers(db: GraphDatabase, name: String, timeout: FiniteDuration): Either[Int, UserSnapshot] =
    try Right(Await.result(db.users(), timeout))
    catch
      case _: TimeoutException => failed(s"Error: the users of database '$name' were not read within $timeout")
      case NonFatal(err) => failed(s"Error reading the users of database '$name': ${oneLine(err)}")

  /** The server's `Security`: none open, which a database with users refuses; TLS and its users secured, which a
    * database with no users refuses (no one could log in)
    */
  private def security(db: GraphDatabase, name: String, users: UserSnapshot,
                       options: GremlinService.Options): Either[Int, Option[Security]] =
    options.tls match
      case TlsSetting.Off =>
        if users.isEmpty then
          Right(None)
        else
          failed(s"Error: database '$name' has users; give --tls-dir, or --tls-cert and --tls-key")
      case setting =>
        if users.isEmpty then
          failed(s"Error: database '$name' has no users; add one with amoebagraph add-user")
        else
          try Right(Some(Security(ServerTls.load(setting, options.host),
            new UserRefresh(() => db.users(), users, options.userRefresh))))
          catch case e: TlsError => failed(s"Error: TLS: ${oneLine(e)}")

  private def start(db: GraphDatabase, options: GremlinService.Options,
                    security: Option[Security]): Either[Int, GremlinServer] =
    try Right(GremlinService.start(AmoebaTinkerGraph.open(db), options, security))
    catch case NonFatal(err) =>
      val cause = Iterator.iterate(err)(_.getCause).takeWhile(_ != null).toList.last
      failed(s"Error: Gremlin Server could not start on ${options.host}:${options.port}: ${oneLine(cause)}")

  /** What `serve` prints once listening: where, and, secured with `tls`, its certificate's SHA-256 fingerprint and,
    * for a generated certificate, its file, for clients to verify or trust it
    */
  def announcement(host: String, port: Int, name: String, tls: Option[LoadedTls]): List[String] =
    tls match
      case None =>
        List(s"AmoebaGraph Gremlin Server listening on $host:$port, database $name")
      case Some(loaded) =>
        List(s"AmoebaGraph Gremlin Server listening on $host:$port (TLS), database $name",
          s"Certificate SHA-256 fingerprint: ${ServerTls.fingerprint(loaded.certificate)}") ++
          loaded.generated.map(cert => s"Self-signed certificate: $cert")
