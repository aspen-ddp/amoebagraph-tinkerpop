package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.amoebagraph.{GraphDatabase, UserSnapshot}
import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import io.netty.handler.ssl.SslContextBuilder
import org.apache.tinkerpop.gremlin.driver.{Client, Cluster, RequestOptions}
import org.apache.tinkerpop.gremlin.driver.exception.ResponseException
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.server.GremlinServer
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode
import org.scalatest.concurrent.{Eventually, ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}

import java.net.{InetSocketAddress, ServerSocket, Socket}
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** `GremlinService` secured: TLS with a generated certificate, and logins checked against the database's users */
class AuthenticationSuite extends AnyFunSuite with Matchers with TimeLimitedTests with Eventually:

  // No test may hang
  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private lazy val aspen = BlockingAspen.shared

  private def freePort(): Int = Using.resource(new ServerSocket(0))(_.getLocalPort)

  /** A secured server of a new database holding the user alice (password "pw") */
  private final class Secured(val db: GraphDatabase, val server: GremlinServer, val port: Int, val cert: os.Path):

    /** A driver connected over TLS, trusting the server's certificate, logging in with `credentials` if given */
    def cluster(credentials: Option[(String, String)]): Cluster =
      val builder = Cluster.build("127.0.0.1").port(port).enableSsl(true)
        .sslContext(SslContextBuilder.forClient().trustManager(cert.toIO).build())
      credentials.foreach((u, pw) => builder.credentials(u, pw))
      builder.create()

    /** `g.V().count()` through a new driver logging in as `user` */
    def count(user: String, password: String): Long =
      withCluster(cluster(Some(user -> password)))(c => g(c).V().count().next())

  private def withSecured(userRefresh: FiniteDuration = 10.seconds)(body: Secured => Unit): Unit =
    val db = aspen.newDatabase()
    Await.result(db.putUser("alice", "pw"), 30.seconds)
    val tls = ServerTls.load(TlsSetting.Directory(os.temp.dir(prefix = "auth-suite"), Nil), "127.0.0.1")
    val users = new UserRefresh(() => db.users(), Await.result(db.users(), 30.seconds), userRefresh)
    users.start()
    val port = freePort()
    val server = GremlinService.start(AmoebaTinkerGraph.open(db),
      GremlinService.Options(port = port, userRefresh = userRefresh), Some(Security(tls, users)))
    try body(new Secured(db, server, port, tls.generated.get))
    finally server.stop().join()

  private def withCluster[A](cluster: Cluster)(body: Cluster => A): A =
    try body(cluster)
    finally cluster.close()

  private def g(cluster: Cluster): GraphTraversalSource =
    traversal().`with`(DriverRemoteConnection.using(cluster, "g"))

  /** The server's error behind what the driver threw */
  private def responseError(e: Throwable): ResponseException =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).collectFirst { case r: ResponseException => r }
      .getOrElse(fail(s"no ResponseException in $e", e))

  private def refused(s: Secured, credentials: Option[(String, String)]): Unit =
    withClue(s"$credentials: "):
      withCluster(s.cluster(credentials)): c =>
        val e = intercept[Exception](g(c).V().count().next())
        val error = responseError(e)
        if credentials.isDefined then
          error.getResponseStatusCode shouldBe ResponseStatusCode.UNAUTHORIZED
          error.getMessage should include ("Username and/or password are incorrect")
        else
          // The server challenges (AUTHENTICATE); a driver with no credentials cannot answer, and fails the request
          // itself with FORBIDDEN
          error.getResponseStatusCode shouldBe ResponseStatusCode.FORBIDDEN

  test("good credentials log in"):
    withSecured(): s =>
      s.count("alice", "pw") shouldBe 0L

  test("a wrong password, an unknown user and no credentials are refused; the server keeps serving"):
    withSecured(): s =>
      withCluster(s.cluster(Some("alice" -> "pw"))): good =>
        g(good).V().count().next() shouldBe 0L
        refused(s, Some("alice" -> "wrong"))
        refused(s, Some("bob" -> "pw"))
        refused(s, None)
        // Nothing a client sends without logging in is run
        withCluster(s.cluster(None)): c =>
          an[Exception] should be thrownBy g(c).addV("p").iterate()
        g(good).V().count().next() shouldBe 0L
        g(good).addV("p").iterate()
        g(good).V().count().next() shouldBe 1L

  test("a non-ASCII name logs in"):
    withSecured(): s =>
      Await.result(s.db.putUser("zoë", "pw"), 30.seconds)
      eventually(timeout(Span(30, Seconds)), interval(Span(200, Millis))):
        s.count("zoë", "pw") shouldBe 0L

  test("a client without TLS cannot connect"):
    withSecured(): s =>
      withCluster(Cluster.build("127.0.0.1").port(s.port).enableSsl(false).credentials("alice", "pw")
          .connectionSetupTimeoutMillis(5000).create()): c =>
        an[Exception] should be thrownBy
          g(c).V().count().promise(_.next()).get(30, TimeUnit.SECONDS)

  test("users added or removed after start take effect within 2 seconds"):
    withSecured(userRefresh = 200.millis): s =>
      Await.result(s.db.putUser("bob", "pw2"), 30.seconds)
      eventually(timeout(Span(2, Seconds)), interval(Span(100, Millis))):
        s.count("bob", "pw2") shouldBe 0L
      Await.result(s.db.removeUser("bob"), 30.seconds) shouldBe true
      eventually(timeout(Span(2, Seconds)), interval(Span(100, Millis))):
        refused(s, Some("bob" -> "pw2"))

  /** `g.V().count()` in `session`, a client of one connection */
  private def sessionCount(session: Client): Long =
    val lang = RequestOptions.build().language("gremlin-lang").addAlias("g", "g").create()
    session.submit("g.V().count()", lang).all().get(30, TimeUnit.SECONDS).get(0).getLong

  /** A session of `user` (one connection, logged in by its first request), kept open while `user` is removed */
  private def removedWhileConnected(s: Secured, user: String, password: String): Unit =
    withCluster(s.cluster(Some(user -> password))): c =>
      val session = c.connect[Client](java.util.UUID.randomUUID().toString)
      try
        sessionCount(session) shouldBe 0L
        Await.result(s.db.removeUser(user), 30.seconds) shouldBe true
        // Past a refresh: a new login is refused
        eventually(timeout(Span(5, Seconds)), interval(Span(100, Millis))):
          refused(s, Some(user -> password))
        sessionCount(session) shouldBe 0L
      finally session.close()

  test("a connection logged in keeps working after its user is removed"):
    withSecured(userRefresh = 200.millis): s =>
      Await.result(s.db.putUser("bob", "pw2"), 30.seconds)
      eventually(timeout(Span(2, Seconds)), interval(Span(100, Millis))):
        s.count("bob", "pw2") shouldBe 0L
      removedWhileConnected(s, "bob", "pw2")
      s.count("alice", "pw") shouldBe 0L

  test("a refresh finding no users keeps the server serving the connections logged in"):
    withSecured(userRefresh = 200.millis): s =>
      removedWhileConnected(s, "alice", "pw")

  test("a refresh that fails or times out keeps the last snapshot"):
    val db = aspen.newDatabase()
    Await.result(db.putUser("alice", "pw"), 30.seconds)
    val first = Await.result(db.users(), 30.seconds)
    val loads = new AtomicInteger(0)
    val load: () => Future[UserSnapshot] = () =>
      if loads.incrementAndGet() % 2 == 1 then
        Future.failed(new RuntimeException("Aspen is unreachable"))
      else
        Promise[UserSnapshot]().future // never completes: times out
    val users = new UserRefresh(load, first, 100.millis)
    users.start()
    eventually(timeout(Span(10, Seconds)), interval(Span(50, Millis))):
      loads.get should be >= 4
    users.current shouldBe theSameInstanceAs (first)
    users.current.check("alice", "pw") shouldBe true

  test("the authenticator runs off the channel's event loop"):
    withSecured(): s =>
      // A connection that never completes TLS keeps its channel unauthenticated
      Using.resource(new Socket()): socket =>
        socket.connect(new InetSocketAddress("127.0.0.1", s.port), 5000)
        val channels = s.server.getServerGremlinExecutor.getChannels
        eventually(timeout(Span(10, Seconds)), interval(Span(50, Millis))):
          channels.asScala should not be empty
        for ch <- channels.asScala do
          val context = ch.pipeline().context("authenticator")
          context should not be null
          context.executor() should not be theSameInstanceAs (ch.eventLoop())
