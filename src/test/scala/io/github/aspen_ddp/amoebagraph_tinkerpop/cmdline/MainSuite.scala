package io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline

import io.github.aspen_ddp.amoebagraph_tinkerpop.server.{GremlinService, TlsSetting}
import io.github.aspen_ddp.aspen.cmdline.CommandLineProgramTests

import java.io.ByteArrayOutputStream
import scala.concurrent.duration.*

class MainSuite extends CommandLineProgramTests:

  programTests(Main)

  test("the commands are serve and list"):
    Main.Commands.map(_.name) shouldBe List("serve", "list")

  test("parses serve options"):
    val chosen = parseClientCommand(Main, "serve", "--port", "9000", "--host", "0.0.0.0", "--workers", "8",
      "--evaluation-timeout", "30s", "--network-cache-dir", "/tmp/cache", "--tls-dir", "/tmp/tls", "name")
      .getOrElse(fail("serve did not parse"))
    chosen.mode shouldBe "serve"
    chosen.name shouldBe "name"
    chosen.server shouldBe GremlinService.Options(host = "0.0.0.0", port = 9000, workers = 8,
      evaluationTimeout = 30.seconds, tls = TlsSetting.Directory(os.Path("/tmp/tls"), Nil))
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

  /** What the parser wrote to standard error when `serve args` failed to parse */
  private def serveRefusal(args: String*): String =
    withTempDir("parse-cmd"): dir =>
      val cfg = emptyFile(dir / "aspen-client-config.yaml")
      val err = ByteArrayOutputStream()
      val parsed = Console.withErr(err):
        Main.buildParser.parse(Seq("serve", "--config", cfg) ++ args, Main.emptyArgs)
      parsed shouldBe None
      err.toString

  test("serve's TLS options set its TLS setting"):
    def tls(args: String*): TlsSetting =
      parseClientCommand(Main, "serve", args*).getOrElse(fail(s"$args did not parse")).server.tls
    tls("--host", "0.0.0.0", "--tls-dir", "d", "g") shouldBe TlsSetting.Directory(os.pwd / "d", Nil)
    tls("--tls-name", "a", "--tls-dir", "d", "--tls-name", "b", "g") shouldBe
      TlsSetting.Directory(os.pwd / "d", List("a", "b"))
    tls("--tls-cert", "c.pem", "--tls-key", "k.pem", "g") shouldBe
      TlsSetting.Files(os.pwd / "c.pem", os.pwd / "k.pem")
    tls("--host", "::1", "g") shouldBe TlsSetting.Off

  test("serve refuses each bad combination of TLS options, and an open host other than loopback"):
    serveRefusal("--tls-cert", "c.pem", "g") should include ("--tls-cert needs --tls-key")
    serveRefusal("--tls-key", "k.pem", "g") should include ("--tls-key needs --tls-cert")
    serveRefusal("--tls-dir", "d", "--tls-cert", "c.pem", "--tls-key", "k.pem", "g") should include (
      "--tls-dir excludes --tls-cert and --tls-key")
    serveRefusal("--tls-dir", "d", "--tls-key", "k.pem", "g") should include (
      "--tls-dir excludes --tls-cert and --tls-key")
    serveRefusal("--tls-name", "a", "g") should include ("--tls-name needs --tls-dir")
    serveRefusal("--host", "0.0.0.0", "g") should include (
      "--host 0.0.0.0 is not a loopback address: give --tls-cert and --tls-key, or --tls-dir")
    serveRefusal("--host", "example.com", "g") should include ("--host example.com is not a loopback address")

  test("isLoopback: localhost and loopback literals only, nothing resolved"):
    for host <- List("localhost", "LOCALHOST", "127.0.0.1", "127.5.6.7", "::1", "0:0:0:0:0:0:0:1") do
      withClue(host)(Main.isLoopback(host) shouldBe true)
    for host <- List("0.0.0.0", "::", "10.0.0.1", "example.com") do
      withClue(host)(Main.isLoopback(host) shouldBe false)

  test("list takes only the client options"):
    parseClientCommand(Main, "list").map(_.mode) shouldBe Some("list")

  // Aspen and gremlin-core must agree on SnakeYAML's major version: otherwise every client config file would fail to
  // load, which no test with the in-memory Aspen notices
  test("Aspen's YAML loading works on this class path"):
    val doc = io.github.aspen_ddp.aspen.common.util.YamlFormat.loadYamlString("system: a\nhosts: [b]\n")
    doc.asInstanceOf[java.util.Map[String, Object]].get("system") shouldBe "a"
