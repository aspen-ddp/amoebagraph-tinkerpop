package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import com.google.protobuf.ByteString
import io.github.aspen_ddp.amoebagraph.Bound
import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.ValueCodec
import org.apache.tinkerpop.gremlin.process.traversal.{P, TextP}
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer
import org.apache.tinkerpop.gremlin.process.traversal.util.AndP
import org.apache.tinkerpop.gremlin.structure.T
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.math.{BigDecimal as JBigDecimal, BigInteger}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import java.util.{Arrays, Date, UUID}
import scala.jdk.CollectionConverters.*
import scala.util.Random

/** `IndexProbe`: a graph step's `has()` conditions as index probes, each a superset of what its conditions accept */
class IndexProbeSuite extends AnyFunSuite with Matchers:

  /** Gremlin's own verdict. A `TextP` on a value that is not a String fails ClassCastException in Gremlin: it accepts
    * nothing there
    */
  private def accepts(c: HasContainer, v: AnyRef): Boolean =
    try c.getPredicate.asInstanceOf[P[AnyRef]].test(v)
    catch case _: ClassCastException => false

  /** The containers of `has(key, p)` as `AmoebaGraphStep.addHasContainer` folds them: an `AndP` split in its parts */
  private def has(key: String, p: P[?]): Vector[HasContainer] =
    p match
      case and: AndP[?] => and.getPredicates.asScala.toVector.flatMap(q => has(key, q))
      case _            => Vector(new HasContainer(key, p))

  private def probe(cs: Seq[HasContainer]): Option[Probe] = IndexProbe.probes(cs).find(_.key == "k")

  private def probeOf(p: P[?]): Probe = probe(has("k", p)).getOrElse(fail(s"no probe for $p"))

  private def enc(v: Any): ByteString = ValueCodec.encode(v)

  private def tag(b: ByteString): Int = b.byteAt(1).toInt

  private def partTag(part: ProbePart): Int =
    part match
      case ProbePart.Exact(v)          => tag(v)
      case ProbePart.Range(Some(f), _) => tag(f.value)
      case ProbePart.Range(_, _)       => -1

  private def jbyte(v: Int): AnyRef = java.lang.Byte.valueOf(v.toByte)
  private def jshort(v: Int): AnyRef = java.lang.Short.valueOf(v.toShort)
  private def jint(v: Int): AnyRef = Integer.valueOf(v)
  private def jlong(v: Long): AnyRef = java.lang.Long.valueOf(v)
  private def jfloat(v: Float): AnyRef = java.lang.Float.valueOf(v)
  private def jdouble(v: Double): AnyRef = java.lang.Double.valueOf(v)

  // ---- generators ----

  private val numberSeeds: Vector[AnyRef] = Vector(
    jbyte(Byte.MinValue), jbyte(Byte.MaxValue), jbyte(0), jbyte(1), jbyte(-1), jbyte(29),
    jshort(Short.MinValue), jshort(Short.MaxValue), jshort(0), jshort(300), jshort(-129), jshort(128),
    jint(Int.MinValue), jint(Int.MaxValue), jint(0), jint(29), jint(300), jint(16777216), jint(16777217),
    jint(-16777217), jint(Int.MaxValue - 63), jint(32768), jint(-32769),
    jlong(Long.MinValue), jlong(Long.MaxValue), jlong(0L), jlong(1L), jlong(-1L), jlong(9007199254740992L),
    jlong(9007199254740993L), jlong(Long.MaxValue - 511), jlong(Long.MaxValue - 512), jlong(Long.MinValue + 1),
    jlong(2147483648L), jlong(-2147483649L),
    jfloat(Float.MinValue), jfloat(Float.MaxValue), jfloat(Float.MinPositiveValue), jfloat(0f), jfloat(-0.0f),
    jfloat(Float.PositiveInfinity), jfloat(Float.NegativeInfinity), jfloat(Float.NaN), jfloat(0.1f), jfloat(0.5f),
    jfloat(-0.5f), jfloat(1.5f), jfloat(16777216f), jfloat(9.223372e18f), jfloat(-9.223372e18f), jfloat(127.5f),
    jfloat(1e10f), jfloat(3.4e38f),
    jdouble(Double.MinValue), jdouble(Double.MaxValue), jdouble(Double.MinPositiveValue), jdouble(0d),
    jdouble(-0.0d), jdouble(Double.PositiveInfinity), jdouble(Double.NegativeInfinity), jdouble(Double.NaN),
    jdouble(0.1d), jdouble(0.5d), jdouble(-0.5d), jdouble(1.5d), jdouble(0.1f.toDouble),
    jdouble(9.223372036854775807e18), jdouble(-9.223372036854775808e18), jdouble(9007199254740994d),
    jdouble(1e300), jdouble(16777217d),
    jdouble(Float.MaxValue.toDouble * 2), jdouble(127.5d), jdouble(2147483647.5d),
    BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(-1), BigInteger.valueOf(Long.MaxValue).add(BigInteger.ONE),
    BigInteger.valueOf(Long.MinValue).subtract(BigInteger.ONE), BigInteger.TEN.pow(30), BigInteger.TEN.pow(30).negate(),
    BigInteger.valueOf(29), BigInteger.TWO.pow(63),
    new JBigDecimal("0.1"), new JBigDecimal("0.5"), new JBigDecimal("29.000"), new JBigDecimal("-0.00"),
    new JBigDecimal(0.1d), new JBigDecimal("1E+3"), new JBigDecimal("9223372036854775807.5"),
    new JBigDecimal("1E+400"), new JBigDecimal("-1E+400"), new JBigDecimal("0.100000001490116119384765625")
  )

  /** A number of any type, often near or equal to one of another type */
  private def genNumber(r: Random): AnyRef =
    r.nextInt(6) match
      case 0 => convert(r, numberSeeds(r.nextInt(numberSeeds.size)))
      case 1 =>
        val unscaled = BigInteger.valueOf((r.nextInt(2001) - 1000).toLong * Seq(1L, 10L, 100L, 1000L)(r.nextInt(4)))
        new JBigDecimal(unscaled, r.nextInt(10) - 3)
      case 2 =>
        r.nextInt(8) match
          case 0 => jbyte(r.nextInt(7) - 3)
          case 1 => jshort(r.nextInt(7) - 3)
          case 2 => jint(r.nextInt(7) - 3)
          case 3 => jlong(r.nextInt(7) - 3)
          case 4 => jfloat((r.nextInt(13) - 6) / 4f)
          case 5 => jdouble((r.nextInt(13) - 6) / 4d)
          case 6 => BigInteger.valueOf(r.nextInt(7) - 3)
          case _ => JBigDecimal.valueOf(r.nextInt(13) - 6, r.nextInt(3))
      case 3 =>
        r.nextInt(4) match
          case 0 => jint(r.nextInt())
          case 1 => jlong(r.nextLong())
          case 2 => jfloat(java.lang.Float.intBitsToFloat(r.nextInt()))
          case _ => jdouble(java.lang.Double.longBitsToDouble(r.nextLong()))
      case _ => numberSeeds(r.nextInt(numberSeeds.size))

  /** `n` as a random numeric type, rounded or truncated as Java's conversions do */
  private def convert(r: Random, n: AnyRef): AnyRef =
    val x = n.asInstanceOf[Number]
    r.nextInt(8) match
      case 0 => jbyte(x.byteValue())
      case 1 => jshort(x.shortValue())
      case 2 => jint(x.intValue())
      case 3 => jlong(x.longValue())
      case 4 => jfloat(x.floatValue())
      case 5 => jdouble(x.doubleValue())
      case 6 =>
        if java.lang.Double.isFinite(x.doubleValue()) || x.isInstanceOf[BigInteger] || x.isInstanceOf[JBigDecimal] then
          bigDecimal(x).toBigInteger
        else n
      case _ =>
        if java.lang.Double.isFinite(x.doubleValue()) || x.isInstanceOf[BigInteger] || x.isInstanceOf[JBigDecimal] then
          val d = bigDecimal(x)
          if r.nextBoolean() then d else d.setScale(d.scale() + r.nextInt(3))
        else n

  private def bigDecimal(x: Number): JBigDecimal =
    x match
      case d: JBigDecimal => d
      case b: BigInteger  => new JBigDecimal(b)
      case f: java.lang.Float  => new JBigDecimal(f.toString)
      case d: java.lang.Double => new JBigDecimal(d.toString)
      case _              => JBigDecimal.valueOf(x.longValue())

  private val stringPieces = Vector("a", "b", "z", "A", "é", "퟿", "", "�", "￿",
    "😀", "𐀀", "\u007F", "\u0080")

  private def genString(r: Random): String =
    (0 until r.nextInt(4)).map(_ => stringPieces(r.nextInt(stringPieces.size))).mkString

  private val instants = Vector(0L, 1L, -1L, 1700000000123L, 1700000000124L, -62135596800000L, 253402300799999L)

  private def genDate(r: Random): Date = new Date(instants(r.nextInt(instants.size)))

  private val offsets = Vector(ZoneOffset.ofHours(-12), ZoneOffset.UTC, ZoneOffset.ofHoursMinutes(5, 30),
    ZoneOffset.ofHours(14))

  private def genDateTime(r: Random): OffsetDateTime =
    val i = Instant.ofEpochMilli(instants(r.nextInt(instants.size))).plusNanos(r.nextInt(3).toLong)
    OffsetDateTime.ofInstant(i, offsets(r.nextInt(offsets.size)))

  private val uuids = Vector(new UUID(0L, 0L), new UUID(-1L, -1L), new UUID(Long.MinValue, 1L),
    new UUID(1L, Long.MinValue), new UUID(42L, 43L))

  private def gen(r: Random, category: Int): AnyRef =
    category match
      case 0 | 1 | 2 => genNumber(r)
      case 3 | 4     => genString(r)
      case 5         => genDate(r)
      case 6         => genDateTime(r)
      case 7         => uuids(r.nextInt(uuids.size))
      case _         => java.lang.Boolean.valueOf(r.nextBoolean())

  private val Categories = 9

  private def genPredicate(r: Random, category: Int): P[?] =
    def v(): AnyRef =
      // Mostly of the stored value's kind, so that predicates often accept
      gen(r, if r.nextInt(5) == 0 then r.nextInt(Categories) else category)
    r.nextInt(9) match
      case 0 => P.eq(v())
      case 1 => P.within((0 to r.nextInt(4)).map(_ => v()).asJava)
      case 2 => P.gt(v())
      case 3 => P.gte(v())
      case 4 => P.lt(v())
      case 5 => P.lte(v())
      case 6 => P.between(v(), v())
      case 7 => P.inside(v(), v())
      case _ => TextP.startingWith(genString(r))

  test("every value a predicate accepts is covered by its probe"):
    val r = new Random(42)
    var checked = 0
    for i <- 0 until 20000 do
      val category = r.nextInt(Categories)
      val value = gen(r, category)
      // Gremlin tests the value as stored: -0.0 is stored as 0.0, a Float NaN canonically
      val stored = ValueCodec.decode(enc(value))
      val containers =
        has("k", genPredicate(r, category)) ++
          (if r.nextInt(3) == 0 then has("k", genPredicate(r, category)) else Vector.empty) ++
          (if r.nextInt(4) == 0 then has(T.label.getAccessor, P.eq("person")) else Vector.empty)
      probe(containers).foreach: p =>
        val encoded = enc(stored)
        val covering = p.parts.count(part => Probe("k", p.kind, Vector(part)).covers(encoded))
        withClue(s"iteration $i: $value (${value.getClass.getSimpleName}) under ${containers.mkString(", ")}: $p"):
          covering should be <= 1
          if containers.forall(c => accepts(c, stored)) then
            checked += 1
            covering shouldBe 1
    checked should be > 2000

  test("numeric equality probes one exact value per type that represents it"):
    def tags(p: P[?]): Vector[Int] =
      val probe = probeOf(p)
      probe.kind shouldBe ProbeKind.Equality
      probe.parts.foreach(_ shouldBe a[ProbePart.Exact])
      probe.parts.map(partTag)
    tags(P.eq(jint(29))) shouldBe (2 to 9).toVector
    tags(P.eq(jint(300))) shouldBe (3 to 9).toVector
    tags(P.eq(jdouble(0.5d))) shouldBe Vector(6, 7, 9)
    // Gremlin compares a Long and a Float or Double as doubles: Long.MaxValue equals 2^63 as Float and as Double
    tags(P.eq(jlong(Long.MaxValue))) shouldBe Vector(5, 6, 7, 8, 9)
    probeOf(P.eq(jlong(Long.MaxValue))).parts should contain allOf (
      ProbePart.Exact(enc(9.223372e18f)), ProbePart.Exact(enc(9.223372036854775807e18)))

  test("numeric equality follows Gremlin's comparison of mixed types"):
    // An Integer and a Float compare as floats: 16777217 equals 16777216f
    probeOf(P.eq(jint(16777217))).parts should contain (ProbePart.Exact(enc(16777216f)))
    // A Double equal to 2^63 equals each Long that rounds to it
    probeOf(P.eq(jdouble(9.223372036854775807e18))).parts should contain (
      ProbePart.Range(Some(Bound(enc(Long.MaxValue - 511), true)), Some(Bound(enc(Long.MaxValue), true))))
    probeOf(P.eq(jdouble(Double.NaN))).parts shouldBe empty

  test("string range bounds containing a character at or above U+D800 are cut there"):
    probeOf(P.gt("ab")).parts shouldBe Vector(ProbePart.Range(Some(Bound(enc("a"), inclusive = true)),
      Some(Bound(ByteString.copyFrom(Array[Byte](ValueCodec.FormatVersion, 11)), inclusive = false))))
    val cut = probeOf(P.lt("a😀")).parts
    cut should have size 1
    cut.head.asInstanceOf[ProbePart.Range].to shouldBe
      Some(Bound(enc("a").concat(ByteString.copyFrom(Array(0xFF.toByte))), inclusive = false))
    probeOf(P.gte("ab")).parts.head.asInstanceOf[ProbePart.Range].from shouldBe Some(Bound(enc("ab"), true))

  test("startingWith probes the prefix's range"):
    val p = probeOf(TextP.startingWith("ab"))
    p.kind shouldBe ProbeKind.BoundedRange
    p.parts shouldBe Vector(ProbePart.Range(Some(Bound(enc("ab"), true)),
      Some(Bound(enc("ab").concat(ByteString.copyFrom(Array(0xFF.toByte))), false))))
    p.covers(enc("ab😀")) shouldBe true
    p.covers(enc("ac")) shouldBe false

  test("within drops duplicate encodings"):
    probeOf(P.within(jint(1), jint(1), jlong(1L))).parts shouldBe probeOf(P.eq(jint(1))).parts
    probeOf(P.within(jint(1), jint(1), jlong(1L))).parts should have size 8

  test("between and inside combine into one bounded range per tag"):
    for p <- Seq(P.between(jint(10), jint(20)), P.inside(jint(10), jint(20))) do
      val probe = probeOf(p)
      probe.kind shouldBe ProbeKind.BoundedRange
      probe.parts.map(partTag) shouldBe (2 to 9).toVector
      probe.covers(enc(15)) shouldBe true
      probe.covers(enc(25)) shouldBe false
      probe.covers(enc(5L)) shouldBe false
    probeOf(P.between("b", "d")).parts should have size 1
    // An equality probe keeps only what the key's range conditions admit
    val eqAndRange = probe(has("k", P.within(jint(1), jint(15))) ++ has("k", P.gt(jint(10)))).get
    eqAndRange.kind shouldBe ProbeKind.Equality
    eqAndRange.covers(enc(15)) shouldBe true
    eqAndRange.covers(enc(1)) shouldBe false

  test("conditions not served yield no probe"):
    val notServed: Seq[P[?]] = Seq(P.neq(jint(1)), P.without(jint(1)), P.outside(jint(1), jint(2)),
      TextP.containing("a"), TextP.endingWith("a"), TextP.regex("a"), P.eq(List(jint(1)).asJava),
      P.eq(Array[Byte](1, 2)), P.eq(null), P.eq(Character.valueOf('a')), P.within(jint(1), null),
      P.gt(new UUID(1L, 2L)), P.gt(java.lang.Boolean.TRUE))
    for p <- notServed do
      withClue(p.toString)(probe(has("k", p)) shouldBe None)
    IndexProbe.probes(has(T.label.getAccessor, P.eq("person")) ++ has(T.id.getAccessor, P.eq("x"))) shouldBe empty

  test("kinds rank as specified"):
    probeOf(P.eq(jint(1))).kind shouldBe ProbeKind.Equality
    probeOf(P.within(jint(1), jint(2))).kind shouldBe ProbeKind.Equality
    probeOf(P.between(jint(1), jint(2))).kind shouldBe ProbeKind.BoundedRange
    probeOf(P.inside(jint(1), jint(2))).kind shouldBe ProbeKind.BoundedRange
    probeOf(TextP.startingWith("a")).kind shouldBe ProbeKind.BoundedRange
    probe(has("k", P.gt(jint(1))) ++ has("k", P.lt(jint(5)))).get.kind shouldBe ProbeKind.BoundedRange
    probeOf(P.gt(jint(1))).kind shouldBe ProbeKind.OpenRange
    ProbeKind.values.toVector shouldBe Vector(ProbeKind.Equality, ProbeKind.BoundedRange, ProbeKind.OpenRange)

  test("probes come one per key, in the order of the keys' first containers"):
    val ps = IndexProbe.probes(has("b", P.eq(jint(1))) ++ has("a", P.gt(jint(1))) ++ has("b", P.lt(jint(5))))
    ps.map(_.key) shouldBe Vector("b", "a")

  test("datetimes probe their instant's whole span of offsets"):
    val t = OffsetDateTime.of(2024, 1, 2, 3, 4, 5, 6, ZoneOffset.UTC)
    val p = probeOf(P.eq(t))
    p.kind shouldBe ProbeKind.Equality
    for o <- offsets do p.covers(enc(t.withOffsetSameInstant(o))) shouldBe true
    p.covers(enc(t.plusNanos(1))) shouldBe false
    probeOf(P.gt(new Date(5L))).covers(enc(new Date(6L))) shouldBe true
    probeOf(P.gt(new Date(5L))).covers(enc(new Date(5L))) shouldBe false

  test("BigDecimals of extreme scale probe quickly, still covering what they accept"):
    val stored: Seq[AnyRef] = Seq(jint(0), jint(1), jint(-1), jlong(Long.MaxValue), jlong(Long.MinValue),
      jfloat(Float.MinPositiveValue), jfloat(-Float.MinPositiveValue), jfloat(Float.PositiveInfinity),
      jdouble(Double.MaxValue), jdouble(-Double.MaxValue), jdouble(Double.NegativeInfinity),
      BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(-1), BigInteger.TEN.pow(30), BigInteger.TEN.pow(30).negate(),
      JBigDecimal.ZERO, new JBigDecimal("1E-999999998"), new JBigDecimal("-1E+999999998"),
      new JBigDecimal("1E+999999999"), new JBigDecimal("-1E-999999999"))
    val extremes = Seq("1E-999999999", "-1E-999999999", "1E+999999999", "-1E+999999999",
      "1.5E-999999999", "123E+999999990").map(new JBigDecimal(_)) ++
      Seq(new JBigDecimal(BigInteger.TEN, Int.MinValue), new JBigDecimal(BigInteger.TEN, Int.MaxValue))
    for v <- extremes; p <- Seq(P.eq(v), P.gt(v), P.gte(v), P.lt(v), P.lte(v)) do
      val started = System.nanoTime()
      val pr = probeOf(p)
      withClue(s"$p: "):
        (System.nanoTime() - started) should be < 5000000000L
        for s <- stored do
          if accepts(new HasContainer("k", p), s) then withClue(s"$s ")(pr.covers(enc(s)) shouldBe true)
