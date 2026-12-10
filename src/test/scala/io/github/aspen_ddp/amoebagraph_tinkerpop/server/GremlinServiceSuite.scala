package io.github.aspen_ddp.amoebagraph_tinkerpop.server

import io.github.aspen_ddp.amoebagraph.{TypedId, Vertex}
import io.github.aspen_ddp.amoebagraph_tinkerpop.BlockingAspen
import org.apache.tinkerpop.gremlin.driver.Cluster
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal
import org.apache.tinkerpop.gremlin.tinkergraph.structure.TinkerGraph
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.net.{ConnectException, InetAddress, InetSocketAddress, NetworkInterface, ServerSocket, Socket}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** Gremlin Server, configured in code, in the same JVM as an Aspen client (each brings its own Netty) */
class GremlinServiceSuite extends AnyFunSuite with Matchers:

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
