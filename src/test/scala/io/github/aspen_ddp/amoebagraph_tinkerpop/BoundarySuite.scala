package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import scala.util.matching.Regex

/** Keeps this project an ordinary user of AmoebaGraph and Aspen: no code in their packages (in Scala a subpackage sees
  * its parent's `private[amoebagraph]`), main code using neither AmoebaGraph's internals (`amoebagraph.impl`) nor
  * Aspen's server nor the `aspen` program. Test code may use Aspen's server for its in-memory fixture. Comments are
  * skipped.
  */
class BoundarySuite extends AnyFunSuite with Matchers:
  private val src = os.pwd / "src"

  /** A package clause of AmoebaGraph's or Aspen's packages, or of their common parent */
  private val foreignPackage =
    raw"(?m)^\s*package\s+io\.github\.aspen_ddp(\.amoebagraph\b(?!_)|\.aspen\b|\s*[:{]?\s*$$)".r
  /** Any use of Aspen's server, by full name or in a braced import, which may span lines */
  private val serverUse = raw"\baspen\.(\{[^}]*\b)?server\b".r
  // A wildcard import of the command line toolkit's package brings in aspen's own Main
  private val aspenProgramUse = raw"\baspen\.cmdline\.(\*|\{[^}]*(\*|\b(Main|AspenArgs)\b)|Main\b|AspenArgs\b)".r
  /** Any use of AmoebaGraph's internals, by full name or in a braced import */
  private val amoebagraphImpl = raw"\bamoebagraph\.(\{[^}]*\b)?impl\b".r

  private def sources(dir: os.Path): Seq[os.Path] =
    if !os.exists(dir) then
      Nil
    else
      os.walk(dir).filter(f => f.ext == "scala" || f.ext == "java")

  /** The number of each line on which a forbidden use ends, ignoring comment lines */
  private def usesIn(text: String, forbidden: Regex*): Seq[Int] =
    val code = text.linesIterator.map: line =>
      val t = line.trim
      if t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") then "" else line
    .mkString("\n")
    forbidden.flatMap(_.findAllMatchIn(code)).map(m => code.take(m.end).count(_ == '\n') + 1).distinct.sorted

  private def uses(dir: os.Path, forbidden: Regex*): Seq[String] =
    for
      file <- sources(dir)
      n <- usesIn(os.read(file), forbidden*)
    yield s"${file.relativeTo(src)}:$n"

  test("the scan finds every form of use and ignores comments"):
    usesIn("package io.github.aspen_ddp.amoebagraph", foreignPackage) shouldBe Seq(1)
    usesIn("package io.github.aspen_ddp.amoebagraph.impl", foreignPackage) shouldBe Seq(1)
    usesIn("package io.github.aspen_ddp.aspen.client", foreignPackage) shouldBe Seq(1)
    usesIn("package io.github.aspen_ddp", foreignPackage) shouldBe Seq(1)
    usesIn("package io.github.aspen_ddp.amoebagraph_tinkerpop", foreignPackage) shouldBe empty
    usesIn("package io.github.aspen_ddp.amoebagraph_tinkerpop.codec", foreignPackage) shouldBe empty
    usesIn("// package io.github.aspen_ddp.amoebagraph", foreignPackage) shouldBe empty

    usesIn("import io.github.aspen_ddp.aspen.server.Host", serverUse) shouldBe Seq(1)
    usesIn("import io.github.aspen_ddp.aspen.{\n  client,\n  server\n}", serverUse) shouldBe Seq(3)
    usesIn("// io.github.aspen_ddp.aspen.server\n/** aspen.server */\n * aspen.server", serverUse) shouldBe empty
    usesIn("import io.github.aspen_ddp.aspen.{client}\nval server = 1", serverUse) shouldBe empty

    usesIn("import io.github.aspen_ddp.aspen.cmdline.*", aspenProgramUse) shouldBe Seq(1)
    usesIn("import io.github.aspen_ddp.aspen.cmdline.{\n  Command,\n  Main as M\n}", aspenProgramUse) shouldBe Seq(3)
    usesIn("import io.github.aspen_ddp.aspen.cmdline.{Command}\nobject Main", aspenProgramUse) shouldBe empty

    usesIn("import io.github.aspen_ddp.amoebagraph.impl.Limits", amoebagraphImpl) shouldBe Seq(1)
    usesIn("import io.github.aspen_ddp.amoebagraph.{\n  GraphId,\n  impl\n}", amoebagraphImpl) shouldBe Seq(3)
    usesIn("import io.github.aspen_ddp.amoebagraph.{GraphId}\nval impl = 1", amoebagraphImpl) shouldBe empty
    usesIn("import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.Blocking", amoebagraphImpl) shouldBe empty

  test("no package under amoebagraph or aspen"):
    uses(src / "main", foreignPackage) shouldBe empty
    uses(src / "test", foreignPackage) shouldBe empty

  test("main code uses neither Aspen's server nor the aspen program"):
    uses(src / "main", serverUse, aspenProgramUse) shouldBe empty

  test("main code uses no AmoebaGraph impl"):
    uses(src / "main", amoebagraphImpl) shouldBe empty
