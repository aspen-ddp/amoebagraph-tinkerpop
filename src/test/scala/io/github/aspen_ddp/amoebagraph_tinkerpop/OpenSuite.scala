package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.commons.configuration2.BaseConfiguration
import org.apache.tinkerpop.gremlin.structure.Graph
import org.apache.tinkerpop.gremlin.structure.util.GraphFactory
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

/** Opening a graph from a configuration; loading through a real client is exercised by the manual run */
class OpenSuite extends AnyFunSuite with Matchers:

  test("missing database key fails naming it"):
    val conf = new BaseConfiguration()
    conf.setProperty(AmoebaTinkerGraph.ClientConfigKey, "/nonexistent/client.yaml")
    val e = intercept[IllegalArgumentException](AmoebaTinkerGraph.open(conf))
    e.getMessage should include (AmoebaTinkerGraph.DatabaseKey)

  test("missing client config key fails naming it"):
    val conf = new BaseConfiguration()
    conf.setProperty(AmoebaTinkerGraph.DatabaseKey, "db")
    val e = intercept[IllegalArgumentException](AmoebaTinkerGraph.open(conf))
    e.getMessage should include (AmoebaTinkerGraph.ClientConfigKey)

  test("GraphFactory finds the static open"):
    val conf = new BaseConfiguration()
    conf.setProperty(Graph.GRAPH, classOf[AmoebaTinkerGraph].getName)
    conf.setProperty(AmoebaTinkerGraph.ClientConfigKey, "/nonexistent/client.yaml")
    // GraphFactory wraps what the reflective call throws
    val thrown = intercept[RuntimeException](GraphFactory.open(conf))
    val causes = Iterator.iterate[Throwable](thrown)(_.getCause).takeWhile(_ != null).toList
    val ours = causes.collectFirst { case e: IllegalArgumentException => e }
    ours.map(_.getMessage).getOrElse("") should include (AmoebaTinkerGraph.DatabaseKey)
