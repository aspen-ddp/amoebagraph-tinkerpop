package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.amoebagraph.{GraphDatabase, TypedId}
import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline.Main
import io.github.aspen_ddp.aspen.common.network.tls.Pem
import io.netty.handler.ssl.SslContextBuilder
import org.apache.tinkerpop.gremlin.driver.{Client, Cluster, RequestOptions}
import org.apache.tinkerpop.gremlin.driver.exception.ResponseException
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.{GraphTraversal, GraphTraversalSource, __}
import org.apache.tinkerpop.gremlin.process.traversal.strategy.optimization.LazyBarrierStrategy
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReadOnlyStrategy
import org.apache.tinkerpop.gremlin.server.GremlinServer
import org.apache.tinkerpop.gremlin.process.traversal.Traverser
import org.apache.tinkerpop.gremlin.structure.{T, Vertex}
import org.apache.tinkerpop.gremlin.util.function.Lambda
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph
import org.apache.tinkerpop.gremlin.util.Tokens
import org.apache.tinkerpop.gremlin.util.message.{RequestMessage, ResponseStatusCode}
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.{ExecutionException, TimeUnit}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Using

/** The `serve` command's server, started as the command starts it (`Main.startServing`) on a free port of 127.0.0.1,
  * against the in-memory Aspen system, reached through `gremlin-driver`
  */
class ServeSuite extends AnyFunSuite with Matchers with TimeLimitedTests:

  // No test may hang
  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private lazy val aspen = BlockingAspen.shared

  private def freePort(): Int = Using.resource(new ServerSocket(0))(_.getLocalPort)

  /** A new database served with `options` (on a free port), and a driver connected to it */
  private def withServer(options: GremlinService.Options = GremlinService.Options())
                        (body: (GraphDatabase, Cluster) => Unit): Unit =
    val (name, db) = aspen.newNamedDatabase()
    val port = freePort()
    val out = new ByteArrayOutputStream()
    val started = Console.withOut(out)(Main.startServing(aspen.client, name, options.copy(port = port)))
    val server = started.getOrElse(fail(s"serve failed: $out"))
    try
      out.toString should include (s"AmoebaGraph Gremlin Server listening on 127.0.0.1:$port, database $name")
      val cluster = Cluster.build("127.0.0.1").port(port).create()
      try body(db, cluster)
      finally cluster.close()
    finally server.stop().join()

  private def g(cluster: Cluster): GraphTraversalSource =
    traversal().`with`(DriverRemoteConnection.using(cluster, "g"))

  /** The server's error behind what the driver threw */
  private def responseError(e: Throwable): ResponseException =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).collectFirst { case r: ResponseException => r }
      .getOrElse(fail(s"no ResponseException in $e", e))

  test("sessionless requests commit"):
    withServer(): (db, cluster) =>
      g(cluster).addV("p").property(T.id, 5L).iterate()
      Await.result(db.getVertex(TypedId.LongId(5).toGraphId), 30.seconds).map(_.label) shouldBe Some("p")

  test("remote transaction commits and rolls back"):
    withServer(): (db, cluster) =>
      val src = g(cluster)
      val rolledBack = src.tx()
      rolledBack.begin[GraphTraversalSource]().addV("p").property(T.id, 7L).iterate()
      rolledBack.rollback()
      src.V(7L).hasNext shouldBe false

      val committed = src.tx()
      committed.begin[GraphTraversalSource]().addV("p").property(T.id, 7L).iterate()
      committed.commit()
      src.V(7L).hasNext shouldBe true
      Await.result(db.getVertex(TypedId.LongId(7).toGraphId), 30.seconds) shouldBe defined

  test("integer ids over the wire"):
    withServer(): (_, cluster) =>
      val src = g(cluster)
      src.addV("p").property(T.id, 1L).iterate()
      src.V(Integer.valueOf(1)).hasNext shouldBe true
      src.V("1").hasNext shouldBe false

  test("a failing request leaves the server serving"):
    withServer(): (_, cluster) =>
      val src = g(cluster)
      val e = intercept[Exception](src.addV("p").property("c", Character.valueOf('c')).iterate())
      responseError(e).getResponseStatusCode should not be ResponseStatusCode.SUCCESS
      src.V().count().next() shouldBe 0L

  test("Groovy is refused: scripts of gremlin-groovy or no language, and lambdas; gremlin-lang is evaluated"):
    withServer(): (_, cluster) =>
      val client = cluster.connect[Client]()
      try
        def refused(script: String, options: RequestOptions): Unit =
          withClue(s"$script: "):
            val e = intercept[ExecutionException](client.submit(script, options).all().get(30, TimeUnit.SECONDS))
            responseError(e).getResponseStatusCode shouldBe ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS
        refused("1+1", RequestOptions.build().language("gremlin-groovy").create())
        refused("System.getProperty('user.name')", RequestOptions.build().language("gremlin-groovy").create())
        // Gremlin Server's default language is gremlin-groovy
        refused("1+1", RequestOptions.build().create())
        // Only gremlin-lang itself, exactly
        refused("g.V().count()", RequestOptions.build().language("Gremlin-Lang").addAlias("g", "g").create())
        refused("1+1", RequestOptions.build().language("nope").create())

        val lang = RequestOptions.build().language("gremlin-lang").addAlias("g", "g").create()
        client.submit("g.V().count()", lang).all().get(30, TimeUnit.SECONDS).get(0).getLong shouldBe 0L
      finally client.close()

      // A lambda in a traversal would be evaluated by the Groovy engine
      val src = g(cluster)
      src.addV("p").iterate()
      val lambda = Lambda.function[Traverser[Vertex], AnyRef]("System.getProperty('user.name')")
      def lambdaRefused(t: GraphTraversal[?, ?]): Unit =
        val e = intercept[ExecutionException](t.promise(_.toList).get(30, TimeUnit.SECONDS))
        responseError(e).getResponseStatusCode shouldBe ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS
      lambdaRefused(src.V().map(lambda))
      // Nested in a child traversal, and in a source instruction
      lambdaRefused(src.V().where(__.map(lambda)))
      lambdaRefused(src.withSack(Lambda.supplier[AnyRef]("System.getProperty('user.name')")).V().sack())
      src.V().count().next() shouldBe 1L

      // In a session too
      val session = cluster.connect[Client](java.util.UUID.randomUUID().toString)
      try
        val e = intercept[ExecutionException](
          session.submit("1+1", RequestOptions.build().language("gremlin-groovy").create()).all().get(30, TimeUnit.SECONDS))
        responseError(e).getResponseStatusCode shouldBe ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS
      finally session.close()

  test("a traversal over the evaluation timeout fails with a timeout, and its worker is freed"):
    // One worker: a request whose walk ignored the interrupt would hold it, and the next request would wait behind it
    withServer(GremlinService.Options(workers = 1, evaluationTimeout = 1.second)): (_, cluster) =>
      val src = g(cluster)
      src.addV("p").property(T.id, 1L).as("a").addE("self").to("a").iterate()
      // Round a self-loop, one walk of its edges per loop, for far longer than the timeout. (Not times(n), which
      // TinkerPop unrolls into n steps before evaluating anything)
      val endless = src.V(1L).repeat(__.out()).until(__.loops().is(P.gt(10000000))).count()
      // The driver's waits are not interruptible: bounded here, so that the test fails rather than hangs
      val e = intercept[ExecutionException](endless.promise(_.next()).get(60, TimeUnit.SECONDS))
      responseError(e).getResponseStatusCode shouldBe ResponseStatusCode.SERVER_ERROR_TIMEOUT
      src.V().count().promise(_.next()).get(30, TimeUnit.SECONDS) shouldBe 1L

  test("io() is refused over bytecode and gremlin-lang, and withoutStrategies does not undo it"):
    val dir = os.temp.dir(prefix = "serve-io")
    try
      withServer(): (db, cluster) =>
        val src = g(cluster)
        src.addV("p").iterate()
        def refusedRemotely(t: GraphTraversal[?, ?]): Unit =
          val e = intercept[ExecutionException](t.promise(_.toList).get(30, TimeUnit.SECONDS))
          responseError(e).getMessage should include (ServedTraversalSource.IoRefused)
        val written = dir / "written.xml"
        refusedRemotely(src.io(written.toString).write())
        refusedRemotely(src.withoutStrategies(classOf[ReadOnlyStrategy], classOf[LazyBarrierStrategy])
          .io(written.toString).write())
        refusedRemotely(src.withStrategies(ReadOnlyStrategy.instance()).io(written.toString).write())

        // A file to read: written in-process, where io() is the graph's own
        val existing = dir / "existing.xml"
        AmoebaTinkerGraph.open(db).traversal().io(existing.toString).write().iterate()
        os.exists(existing) shouldBe true
        refusedRemotely(src.io(existing.toString).read())

        val client = cluster.connect[Client]()
        try
          val lang = RequestOptions.build().language("gremlin-lang").addAlias("g", "g").create()
          for script <- List(s"g.io('$written').write()", s"g.io('$existing').read()",
                             s"g.withoutStrategies(ReadOnlyStrategy).io('$written').write()") do
            withClue(s"$script: "):
              val e = intercept[ExecutionException](client.submit(script, lang).all().get(30, TimeUnit.SECONDS))
              responseError(e).getMessage should include (ServedTraversalSource.IoRefused)
        finally client.close()

        os.exists(written) shouldBe false
        src.V().count().next() shouldBe 1L
    finally os.remove.all(dir)

  test("a commit interrupted by the evaluation timeout: what the client sees"):
    val own = BlockingAspen()
    try
      val (name, _) = own.newNamedDatabase()
      val port = freePort()
      val server = Console.withOut(new ByteArrayOutputStream())(Main.startServing(own.client, name,
        GremlinService.Options(port = port, workers = 1, evaluationTimeout = 2.seconds))).toOption.get
      try
        val cluster = Cluster.build("127.0.0.1").port(port).create()
        try
          val src = g(cluster)
          own.dropTransactionMessages(true)
          val e = intercept[ExecutionException](
            src.addV("p").property(T.id, 9L).promise(_.iterate()).get(60, TimeUnit.SECONDS))
          own.dropTransactionMessages(false)
          val error = responseError(e)
          // Not the timeout error: the interrupted commit's TransactionException answers first
          error.getResponseStatusCode shouldBe ResponseStatusCode.SERVER_ERROR
          error.getMessage should include ("may have committed")
          // The worker is free again
          src.V().count().promise(_.next()).get(30, TimeUnit.SECONDS)
        finally cluster.close()
      finally server.stop().join()
    finally own.shutdown()

  test("serve fails with a one-line error when the database does not load in time"):
    val (name, _) = aspen.newNamedDatabase()
    val out = new ByteArrayOutputStream()
    val started = Console.withOut(out)(Main.startServing(aspen.client, name,
      GremlinService.Options(port = freePort()), loadTimeout = 1.nanosecond))
    started shouldBe Left(1)
    out.toString.trim shouldBe s"Error: database '$name' did not load within 1 nanosecond"

  test("serve fails with a one-line error when the database does not exist"):
    val out = new ByteArrayOutputStream()
    val started = Console.withOut(out)(Main.startServing(aspen.client, "no-such-database",
      GremlinService.Options(port = freePort())))
    started shouldBe Left(1)
    out.toString.trim shouldBe "Error: database 'no-such-database' not found"

  test("an open server is announced in one line, whatever its host"):
    Main.announcement("127.0.0.1", 8182, "g", None) shouldBe
      List("AmoebaGraph Gremlin Server listening on 127.0.0.1:8182, database g")
    Main.announcement("0.0.0.0", 9000, "g", None) shouldBe
      List("AmoebaGraph Gremlin Server listening on 0.0.0.0:9000, database g")

  /** `Main.startServing` of `name` with `options` on a free port: its result, port and output lines */
  private def startServing(name: String, options: GremlinService.Options): (Either[Int, GremlinServer], Int, List[String]) =
    val port = freePort()
    val out = new ByteArrayOutputStream()
    val started = Console.withOut(out)(Main.startServing(aspen.client, name, options.copy(port = port)))
    (started, port, out.toString.linesIterator.toList)

  /** A new database holding the user alice (password "pw") */
  private def databaseWithUser(): String =
    val (name, db) = aspen.newNamedDatabase()
    Await.result(db.putUser("alice", "pw"), 30.seconds)
    name

  test("a database with users is not served open, even on loopback"):
    val name = databaseWithUser()
    val (started, _, out) = startServing(name, GremlinService.Options())
    started shouldBe Left(1)
    out shouldBe List(s"Error: database '$name' has users; give --tls-dir, or --tls-cert and --tls-key")

  test("a database with no users is not served with TLS"):
    val (name, _) = aspen.newNamedDatabase()
    val dir = os.temp.dir(prefix = "serve-tls") / "tls"
    val (started, _, out) = startServing(name, GremlinService.Options(tls = TlsSetting.Directory(dir, Nil)))
    started shouldBe Left(1)
    out shouldBe List(s"Error: database '$name' has no users; add one with amoebagraph add-user")
    os.exists(dir) shouldBe false

  test("a TLS setting that cannot be used fails with a one-line error"):
    val name = databaseWithUser()
    val file = os.temp(prefix = "serve-tls")
    val (started, _, out) = startServing(name, GremlinService.Options(tls = TlsSetting.Directory(file, Nil)))
    started shouldBe Left(1)
    out.size shouldBe 1
    out.head should startWith ("Error: TLS: ")

  test("a secured server announces its certificate, logs clients in over TLS, and reuses its certificate"):
    val name = databaseWithUser()
    val dir = os.temp.dir(prefix = "serve-tls") / "tls"
    val options = GremlinService.Options(tls = TlsSetting.Directory(dir, Nil))
    def served(): String =
      val (started, port, out) = startServing(name, options)
      val server = started.getOrElse(fail(s"serve failed: $out"))
      try
        val cert = dir / "cert.pem"
        val fingerprint = ServerTls.fingerprint(Pem.decodeCertificate(os.read(cert)))
        out shouldBe List(
          s"AmoebaGraph Gremlin Server listening on 127.0.0.1:$port (TLS), database $name",
          s"Certificate SHA-256 fingerprint: $fingerprint",
          s"Self-signed certificate: $cert")
        val cluster = Cluster.build("127.0.0.1").port(port).enableSsl(true)
          .sslContext(SslContextBuilder.forClient().trustManager(cert.toIO).build())
          .credentials("alice", "pw").create()
        try g(cluster).V().count().next() shouldBe 0L
        finally cluster.close()
        fingerprint
      finally server.stop().join()
    val first = served()
    served() shouldBe first

  test("GremlinLangOnly refuses scripts not of gremlin-lang and traversals with lambdas"):
    def eval(language: Option[String]) =
      val b = RequestMessage.build(Tokens.OPS_EVAL).addArg(Tokens.ARGS_GREMLIN, "g.V()")
      language.foreach(l => b.addArg(Tokens.ARGS_LANGUAGE, l))
      b.create()
    def bytecode(t: org.apache.tinkerpop.gremlin.process.traversal.Traversal.Admin[?, ?]) =
      RequestMessage.build(Tokens.OPS_BYTECODE).processor("traversal")
        .addArg(Tokens.ARGS_GREMLIN, t.getBytecode).create()
    GremlinLangOnly.refusal(eval(Some("gremlin-lang"))) shouldBe None
    GremlinLangOnly.refusal(eval(Some("gremlin-groovy"))) shouldBe defined
    GremlinLangOnly.refusal(eval(None)) shouldBe defined
    val src = traversal().`with`(TinkerGraph.open())
    GremlinLangOnly.refusal(bytecode(src.V().out().asAdmin)) shouldBe None
    val lambda = Lambda.function[Traverser[Vertex], AnyRef]("it.get()")
    GremlinLangOnly.refusal(bytecode(src.V().map(lambda).asAdmin)) shouldBe defined
