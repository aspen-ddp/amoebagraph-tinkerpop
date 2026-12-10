package io.github.aspen_ddp.amoebagraph_tinkerpop

import com.google.protobuf.ByteString
import io.github.aspen_ddp.amoebagraph.{TypedId, Vertex}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{Callable, Executors}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** BlockingAspen: an in-memory Aspen system that application threads, the test's own included, block on */
class BlockingAspenSuite extends AnyFunSuite with Matchers:

  test("a database is created, written and read by blocking calls from the test thread"):
    val aspen = BlockingAspen()
    try
      val db = aspen.newDatabase()
      val tx = db.newTransaction()
      val id = TypedId.LongId(1).toGraphId
      tx.addVertex(id, "person", Map("name" -> ByteString.copyFromUtf8("a")))
      Await.result(tx.commit(), 30.seconds)
      Await.result(db.getVertex(id), 30.seconds) shouldBe Some(Vertex(id, "person"))
    finally aspen.shutdown()

  test("concurrent committing transactions on several threads all complete"):
    val Threads = 8
    val CommitsPerThread = 20
    val aspen = BlockingAspen()
    val pool = Executors.newFixedThreadPool(Threads)
    try
      val db = aspen.newDatabase()
      val ids = (0 until Threads).map: t =>
        (0 until CommitsPerThread).map(c => TypedId.LongId(t * 1000L + c).toGraphId)
      val tasks = ids.map: threadIds =>
        (() =>
          threadIds.foreach: id =>
            val tx = db.newTransaction()
            tx.addVertex(id, "v")
            Await.result(tx.commit(), 30.seconds)
        ): Callable[Unit]
      pool.invokeAll(tasks.asJava, 120, java.util.concurrent.TimeUnit.SECONDS).asScala.foreach(_.get())
      for id <- ids.flatten do
        Await.result(db.getVertex(id), 30.seconds) shouldBe Some(Vertex(id, "v"))
    finally
      pool.shutdownNow()
      aspen.shutdown()
