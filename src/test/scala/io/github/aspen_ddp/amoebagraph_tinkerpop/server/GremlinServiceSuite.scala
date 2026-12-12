package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.amoebagraph.{TypedId, Vertex}
import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import io.github.aspen_ddp.amoebagraph_tinkerpop.strategy.IndexPlan
import org.apache.tinkerpop.gremlin.structure.T
import org.apache.tinkerpop.gremlin.driver.{Client, Cluster, RequestOptions}
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import java.io.{BufferedReader, InputStreamReader}
import java.net.{ConnectException, InetAddress, InetSocketAddress, NetworkInterface, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Gremlin Server, configured in code, in the same JVM as an Aspen client (each brings its own Netty) */
class GremlinServiceSuite extends AnyFunSuite with Matchers with TimeLimitedTests:

  // No test may hang
  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private def freePort(): Int = Using.resource(new ServerSocket(0))(_.getLocalPort)

  test("serves a TinkerGraph while an Aspen system runs in the same JVM"):
    val aspen = BlockingAspen()
    try
      val db = aspen.newDatabase()
      val id = TypedId.LongId(1).toGraphId
      val tx = db.newTransaction()
      tx.addVertex(id, "person")
      Await.result(tx.commit(), 30.seconds)

      val port = freePort()
      val server = GremlinService.start(TinkerGraph.open(), GremlinService.Options(port = port))
      try
        val cluster = Cluster.build("127.0.0.1").port(port).create()
        try
          val g = traversal().`with`(DriverRemoteConnection.using(cluster, "g"))
          g.addV("x").iterate()
          g.V().count().next() shouldBe 1L
        finally cluster.close()
      finally server.stop().join()

      Await.result(db.getVertex(id), 30.seconds) shouldBe Some(Vertex(id, "person"))
    finally aspen.shutdown()

  test("index services work through the server, and the declared index answers has()"):
    val aspen = BlockingAspen()
    try
      val db = aspen.newDatabase()
      val graph = AmoebaTinkerGraph.open(db)
      graph.addVertex(T.label, "person", "name", "x")
      graph.tx().commit()
      val port = freePort()
      val server = GremlinService.start(graph, GremlinService.Options(port = port))
      try
        val cluster = Cluster.build("127.0.0.1").port(port).create()
        try
          val client = cluster.connect[Client]()
          val lang = RequestOptions.build().language("gremlin-lang").addAlias("g", "g").create()
          def submit(script: String) = client.submit(script, lang).all().get(60, java.util.concurrent.TimeUnit.SECONDS).asScala
            .map(_.getObject.asInstanceOf[java.util.Map[String, AnyRef]]).toList
          val declared = submit("g.call('amoeba.index.declare', ['label':'person', 'key':'name'])")
          declared.map(_.get("key")) shouldBe List("name")
          submit("g.call('amoeba.index.list')").map(m => (m.get("label"), m.get("key"))) shouldBe List(("person", "name"))
          aspen.awaitIndex(db, "person", "name")
          val before = IndexPlan.lookups.get
          client.submit("g.V().has('person','name','x')", lang).all().get(60, java.util.concurrent.TimeUnit.SECONDS).size shouldBe 1
          IndexPlan.lookups.get should be > before
        finally cluster.close()
      finally server.stop().join()
    finally aspen.shutdown()

  test("listens on 127.0.0.1 by default"):
    GremlinService.Options().host shouldBe "127.0.0.1"
    val port = freePort()
    val server = GremlinService.start(TinkerGraph.open(), GremlinService.Options(port = port))
    try
      val nonLoopback = NetworkInterface.networkInterfaces().iterator().asScala
        .filter(_.isUp)
        .flatMap(_.inetAddresses().iterator().asScala)
        .filter(a => !a.isLoopbackAddress && !a.isLinkLocalAddress)
        .toList
      for address <- nonLoopback do
        withClue(s"$address: "):
          a[ConnectException] should be thrownBy
            Using.resource(new Socket())(_.connect(new InetSocketAddress(address, port), 2000))
      // The server does listen, on loopback
      Using.resource(new Socket())(_.connect(new InetSocketAddress(InetAddress.getLoopbackAddress, port), 2000))
    finally server.stop().join()

  /** The status line of the answer to a WebSocket handshake for /gremlin on 127.0.0.1:`port`, with `origin` if given */
  private def handshake(port: Int, origin: Option[String]): String =
    Using.resource(new Socket()): socket =>
      socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
      socket.setSoTimeout(10000)
      val request =
        s"GET /gremlin HTTP/1.1\r\n" +
        s"Host: 127.0.0.1:$port\r\n" +
        "Upgrade: websocket\r\n" +
        "Connection: Upgrade\r\n" +
        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
        "Sec-WebSocket-Version: 13\r\n" +
        origin.map(o => s"Origin: $o\r\n").getOrElse("") +
        "\r\n"
      socket.getOutputStream.write(request.getBytes(StandardCharsets.US_ASCII))
      socket.getOutputStream.flush()
      new BufferedReader(new InputStreamReader(socket.getInputStream, StandardCharsets.US_ASCII)).readLine()

  private def withTinkerServer(body: Int => Unit): Unit =
    val port = freePort()
    val server = GremlinService.start(TinkerGraph.open(), GremlinService.Options(port = port))
    try body(port)
    finally server.stop().join()

  test("a WebSocket upgrade from a web page of another origin is refused"):
    withTinkerServer: port =>
      for origin <- List("http://evil.example", s"http://evil.example:$port", "https://evil.example",
                         // DNS rebinding: a name the attacker controls, resolving to 127.0.0.1, on the server's port
                         s"http://rebind.evil.example:$port", "null", s"http://localhost:${port + 1}",
                         s"http://127.0.0.1:${port + 1}", "http://localhost", "not a url") do
        withClue(s"Origin $origin: "):
          handshake(port, Some(origin)) should startWith ("HTTP/1.1 403")

  test("a WebSocket upgrade with no Origin, or the server's own, is accepted"):
    withTinkerServer: port =>
      handshake(port, None) should startWith ("HTTP/1.1 101")
      for origin <- List(s"http://127.0.0.1:$port", s"http://localhost:$port", s"http://LOCALHOST:$port",
                         s"ws://127.0.0.1:$port", s"https://localhost:$port", s"http://[::1]:$port") do
        withClue(s"Origin $origin: "):
          handshake(port, Some(origin)) should startWith ("HTTP/1.1 101")

  test("the Java driver, which sends an Origin, connects"):
    withTinkerServer: port =>
      val cluster = Cluster.build("127.0.0.1").port(port).create()
      try
        val g = traversal().`with`(DriverRemoteConnection.using(cluster, "g"))
        g.addV("x").iterate()
        g.V().count().promise(_.next()).get(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe 1L
      finally cluster.close()

  test("own origins: the rule"):
    val own = OriginCheck.ownHosts("127.0.0.1")
    def allowed(origin: String, port: Int = 8182) = OriginCheck.allowed(origin, own, port)
    allowed("http://127.0.0.1:8182") shouldBe true
    allowed("http://127.0.0.5:8182") shouldBe true
    allowed("http://localhost:8182") shouldBe true
    allowed("http://[0:0:0:0:0:0:0:1]:8182") shouldBe true
    allowed("http://localhost:80", port = 80) shouldBe true
    allowed("http://localhost", port = 80) shouldBe true
    allowed("https://localhost", port = 443) shouldBe true
    allowed("https://localhost", port = 80) shouldBe false
    allowed("http://localhost.evil.example:8182") shouldBe false
    allowed("http://127.0.0.1.evil.example:8182") shouldBe false
    allowed("ftp://localhost:8182") shouldBe false
    allowed("http://user@localhost:8182") shouldBe false
    allowed("http://localhost:8182/path") shouldBe false
    // A name given as --host is the server's own; a wildcard is not a host
    OriginCheck.allowed("http://db.example:8182", OriginCheck.ownHosts("db.example"), 8182) shouldBe true
    OriginCheck.allowed("http://db.example:8182", own, 8182) shouldBe false
    OriginCheck.ownHosts("0.0.0.0").contains(OriginCheck.normalise("0.0.0.0")) shouldBe false
    OriginCheck.ownHosts("::").contains(OriginCheck.normalise("::")) shouldBe false
