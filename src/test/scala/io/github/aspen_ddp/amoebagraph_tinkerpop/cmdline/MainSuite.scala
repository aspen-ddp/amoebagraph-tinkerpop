package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph_tinkerpop.server.GremlinService
import io.github.aspen_ddp.aspen.cmdline.CommandLineProgramTests

import scala.concurrent.duration.*

class MainSuite extends CommandLineProgramTests:

  programTests(Main)

  test("the commands are serve and list"):
    Main.Commands.map(_.name) shouldBe List("serve", "list")

  test("parses serve options"):
    val chosen = parseClientCommand(Main, "serve", "--port", "9000", "--host", "0.0.0.0", "--workers", "8",
      "--evaluation-timeout", "30s", "--network-cache-dir", "/tmp/cache", "name").getOrElse(fail("serve did not parse"))
    chosen.mode shouldBe "serve"
    chosen.name shouldBe "name"
    chosen.server shouldBe GremlinService.Options(host = "0.0.0.0", port = 9000, workers = 8,
      evaluationTimeout = 30.seconds)
    chosen.client.networkCacheDir shouldBe Some(os.Path("/tmp/cache"))

    val defaults = parseClientCommand(Main, "serve", "name").getOrElse(fail("serve did not parse"))
    defaults.name shouldBe "name"
    defaults.server shouldBe GremlinService.Options()
    defaults.server shouldBe GremlinService.Options(host = "127.0.0.1", port = 8182, workers = 256,
      evaluationTimeout = 10.minutes)
    defaults.client.networkCacheDir shouldBe None

  test("serve refuses a missing name and bad numbers"):
    parseClientCommand(Main, "serve").isEmpty shouldBe true
    parseClientCommand(Main, "serve", "--port", "70000", "name").isEmpty shouldBe true
    parseClientCommand(Main, "serve", "--workers", "0", "name").isEmpty shouldBe true
    parseClientCommand(Main, "serve", "--evaluation-timeout", "0s", "name").isEmpty shouldBe true
    parseClientCommand(Main, "serve", "").isEmpty shouldBe true

  test("list takes only the client options"):
    parseClientCommand(Main, "list").map(_.mode) shouldBe Some("list")

  // gremlin-core's SnakeYAML 2.0 would evict Aspen's 1.25 (build.sbt): every client config file would then fail to
  // load, which no test with the in-memory Aspen notices
  test("Aspen's YAML loading works on this class path"):
    val doc = io.github.aspen_ddp.aspen.common.util.YamlFormat.loadYamlString("system: a\nhosts: [b]\n")
    doc.asInstanceOf[java.util.Map[String, Object]].get("system") shouldBe "a"
