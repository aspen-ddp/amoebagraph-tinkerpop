package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph.GraphDatabase
import io.github.aspen_ddp.amoebagraph.error.NoSuchDatabase
import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
import io.github.aspen_ddp.amoebagraph_tinkerpop.server.GremlinService
import io.github.aspen_ddp.aspen.client.AspenClient
import io.github.aspen_ddp.aspen.cmdline.{ClientSession, Command, CommandLineProgram}
import io.github.aspen_ddp.aspen.cmdline.ClientSession.createAspenClient
import io.github.aspen_ddp.aspen.cmdline.CommandSupport.{configureLogging, list_entries}
import org.apache.tinkerpop.gremlin.server.GremlinServer
import scopt.OptionDef

import java.net.InetAddress
import java.util.concurrent.TimeoutException
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

/** The `amoebagraph-tinkerpop` command line program */
object Main extends CommandLineProgram[TinkerpopArgs]("amoebagraph-tinkerpop"):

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
        text(s"Address to listen on. There is no authentication: any other than loopback lets everyone who can " +
          s"reach it read and change the database. Default: ${defaults.host}").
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

      arg[String]("<database-name>").
        text("Name of the database to serve. It must already exist; create one with amoebagraph create").
        action((x, c) => c.copy(name = x)).
        validate(x => if x.nonEmpty then success else failure("Database name must not be empty")),
    )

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

  /** Loads the database `name` (never creates it: a mistyped name fails rather than serving an empty new database)
    * and starts Gremlin Server on it, printing the `announcement`. On failure (the database absent, or not loaded within
    * `loadTimeout`, the server not started), prints a one-line error and yields the exit code
    */
  def startServing(client: AspenClient, name: String, options: GremlinService.Options,
                   loadTimeout: FiniteDuration = LoadTimeout): Either[Int, GremlinServer] =
    val loaded =
      try Await.ready(GraphDatabase.load(client, name), loadTimeout).value.get
      catch case _: TimeoutException => Failure(new TimeoutException())
    loaded match
      case Failure(_: TimeoutException) =>
        println(s"Error: database '$name' did not load within $loadTimeout")
        Left(1)
      case Failure(_: NoSuchDatabase) =>
        println(s"Error: database '$name' not found")
        Left(1)
      case Failure(err) =>
        println(s"Error loading database '$name': ${err.getMessage}")
        Left(1)
      case Success(db) =>
        try
          val server = GremlinService.start(AmoebaTinkerGraph.open(db), options)
          announcement(options.host, options.port, name).foreach(println)
          Right(server)
        catch case NonFatal(err) =>
          val cause = Iterator.iterate(err)(_.getCause).takeWhile(_ != null).toList.last
          println(s"Error: Gremlin Server could not start on ${options.host}:${options.port}: ${cause.getMessage}")
          Left(1)

  /** What `serve` prints once listening: where, and, for a host that is not a loopback address, that anyone reaching it
    * can read and change the database
    */
  def announcement(host: String, port: Int, name: String): List[String] =
    val listening = s"AmoebaGraph Gremlin Server listening on $host:$port, database $name"
    val loopback = Try(InetAddress.getByName(host).isLoopbackAddress).getOrElse(false)
    if loopback then
      List(listening)
    else
      List(listening,
        s"Warning: no authentication; anyone who can reach $host:$port can read and change the database")
