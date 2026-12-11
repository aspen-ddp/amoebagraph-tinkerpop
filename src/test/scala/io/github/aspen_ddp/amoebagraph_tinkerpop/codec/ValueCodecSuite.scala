package io.github.aspen_ddp.amoebagraph_tinkerpop.codec

import com.google.protobuf.ByteString
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

import java.math.{BigDecimal as JBigDecimal, BigInteger}
import java.time.{OffsetDateTime, ZoneOffset}
import java.util.{Arrays, Date, UUID}
import scala.jdk.CollectionConverters.*

class ValueCodecSuite extends AnyFunSuite with Matchers:

  private def roundTrip(v: Any): AnyRef = ValueCodec.decode(ValueCodec.encode(v))

  private def cmp(a: Any, b: Any): Int =
    Arrays.compareUnsigned(ValueCodec.encode(a).toByteArray, ValueCodec.encode(b).toByteArray)

  private def jl(l: Any*): java.util.List[Any] = l.asJava

  test("a java.util.Date subclass is stored as a Date: java.sql.Timestamp loses its sub-millisecond nanos"):
    val ts = new java.sql.Timestamp(1700000000123L)
    ts.setNanos(123456789)
    val back = roundTrip(ts)
    back.getClass shouldBe classOf[Date]
    back shouldBe new Date(1700000000123L)
    roundTrip(new java.sql.Date(86400000L)).getClass shouldBe classOf[Date]

  test("every type round-trips"):
    val values: List[AnyRef] = List(
      java.lang.Boolean.TRUE, java.lang.Boolean.FALSE,
      java.lang.Byte.valueOf(-5.toByte), java.lang.Short.valueOf(300.toShort),
      java.lang.Integer.valueOf(Int.MinValue), java.lang.Long.valueOf(Long.MinValue), java.lang.Long.valueOf(Long.MaxValue),
      java.lang.Float.valueOf(1.5f), java.lang.Double.valueOf(-2.25),
      java.lang.Double.valueOf(Double.NegativeInfinity),
      BigInteger.ZERO, new BigInteger("-123456789012345678901234567890"), new BigInteger("98765432109876543210"),
      new JBigDecimal("1.5"), new JBigDecimal("-1e30"), JBigDecimal.ZERO,
      "", "héllo 世界",
      UUID.randomUUID(), new Date(-86400000L), new Date(1700000000123L),
      OffsetDateTime.of(2020, 1, 2, 3, 4, 5, 6, ZoneOffset.ofHours(-5)),
      java.util.List.of[Any](1, "a"), new java.util.LinkedHashSet[Any](jl("x", 2)), java.util.Map.of[Any, Any]("k", 1)
    )
    for v <- values do
      val back = roundTrip(v)
      back shouldBe (v match
        case b: JBigDecimal => b.stripTrailingZeros()
        case other          => other
      )
    roundTrip(Double.NaN).asInstanceOf[java.lang.Double].isNaN shouldBe true
    roundTrip(Float.NaN).asInstanceOf[java.lang.Float].isNaN shouldBe true
    roundTrip(Array[Byte](1, 2, 3)).asInstanceOf[Array[Byte]].toList shouldBe List[Byte](1, 2, 3)
    roundTrip(java.util.List.of[Any]()) shouldBe java.util.List.of[Any]()

  test("nested collections round-trip"):
    val v = List(Map("a" -> Set(1)))
    val back = roundTrip(v).asInstanceOf[java.util.List[?]]
    back.size shouldBe 1
    val m = back.get(0).asInstanceOf[java.util.Map[?, ?]]
    m.get("a").asInstanceOf[java.util.Set[?]].asScala.toSet shouldBe Set(1)
    ValueCodec.encode(v) shouldBe ValueCodec.encode(jl(java.util.Map.of("a", java.util.Set.of(1))))

  test("equal values encode equally"):
    ValueCodec.encode(-0.0) shouldBe ValueCodec.encode(0.0)
    ValueCodec.encode(-0.0f) shouldBe ValueCodec.encode(0.0f)
    ValueCodec.encode(Double.NaN) shouldBe ValueCodec.encode(java.lang.Double.longBitsToDouble(0x7ff8000000000123L))
    ValueCodec.encode(Float.NaN) shouldBe ValueCodec.encode(java.lang.Float.intBitsToFloat(0x7fc00123))
    ValueCodec.encode(Set(1, 2, 3, 4)) shouldBe ValueCodec.encode(Set(4, 3, 2, 1))
    val s1 = new java.util.LinkedHashSet[Any](jl("b", "a", "c"))
    val s2 = new java.util.LinkedHashSet[Any](jl("c", "b", "a"))
    ValueCodec.encode(s1) shouldBe ValueCodec.encode(s2)
    ValueCodec.encode(Map("a" -> 1, "b" -> 2)) shouldBe ValueCodec.encode(Map("b" -> 2, "a" -> 1))
    ValueCodec.encode(new JBigDecimal("1.0")) shouldBe ValueCodec.encode(new JBigDecimal("1.00"))
    ValueCodec.encode(new JBigDecimal("100")) shouldBe ValueCodec.encode(new JBigDecimal("1E+2"))

  test("scalar order is byte order"):
    def sorted(vs: List[Any]): Unit =
      for List(a, b) <- vs.sliding(2) do cmp(a, b) should be < 0
    sorted(List(false, true))
    sorted(List(Byte.MinValue, -1.toByte, 0.toByte, 1.toByte, Byte.MaxValue))
    sorted(List(Short.MinValue, (-1).toShort, 0.toShort, 7.toShort, Short.MaxValue))
    sorted(List(Int.MinValue, -1, 0, 1, Int.MaxValue))
    sorted(List(Long.MinValue, -1L, 0L, 1L, 256L, Long.MaxValue))
    sorted(List(Float.NegativeInfinity, -1e10f, -1.5f, -Float.MinPositiveValue, 0.0f, Float.MinPositiveValue, 1.5f,
      Float.MaxValue, Float.PositiveInfinity))
    sorted(List(Double.NegativeInfinity, -1e300, -1.5, -Double.MinPositiveValue, 0.0, Double.MinPositiveValue, 1.5,
      Double.MaxValue, Double.PositiveInfinity))
    sorted(List(new BigInteger("-100000000000000000000"), new BigInteger("-256"), new BigInteger("-255"), BigInteger.valueOf(-1),
      BigInteger.ZERO, BigInteger.ONE, new BigInteger("255"), new BigInteger("256"), new BigInteger("100000000000000000000")))
    sorted(List("", "a", "ab", "b", "é", "世", "😀"))
    sorted(List(new UUID(Long.MinValue, 0), new UUID(-1, -1), new UUID(0, 0), new UUID(0, 1), new UUID(Long.MaxValue, 0)))
    sorted(List(new Date(-86400000L), new Date(-1), new Date(0), new Date(1), new Date(1700000000000L)))
    val z = ZoneOffset.UTC
    sorted(List(OffsetDateTime.of(1960, 1, 1, 0, 0, 0, 0, z), OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 0, z),
      OffsetDateTime.of(1970, 1, 1, 0, 0, 0, 5, z), OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, z)))
    // an earlier instant sorts first whatever its offset
    cmp(OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHours(5)), OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, z)) should be < 0
    // the same instant: the smaller offset sorts first
    val plus5 = OffsetDateTime.of(2020, 1, 1, 5, 0, 0, 0, ZoneOffset.ofHours(5))
    val utc = OffsetDateTime.of(2020, 1, 1, 0, 0, 0, 0, z)
    plus5.toInstant shouldBe utc.toInstant
    cmp(utc, plus5) should be < 0

  test("unsupported types are refused"):
    for v <- List[Any](new Object, 'c', null) do
      ValueCodec.isSupported(v) shouldBe false
      an[IllegalArgumentException] should be thrownBy ValueCodec.encode(v)
    an[IllegalArgumentException] should be thrownBy ValueCodec.encode(jl("a", new Object))
    ValueCodec.isSupported("x") shouldBe true
    ValueCodec.isSupported(jl(1, "a")) shouldBe true

  test("foreign bytes decode raw"):
    ValueCodec.decode(ByteString.copyFromUtf8("hello")).asInstanceOf[Array[Byte]].toList shouldBe "hello".getBytes.toList
    val unknown = ByteString.copyFrom(Array[Byte](ValueCodec.FormatVersion, 99, 1, 2))
    ValueCodec.decode(unknown).asInstanceOf[Array[Byte]].toList shouldBe unknown.toByteArray.toList
    val truncated = ByteString.copyFrom(Array[Byte](ValueCodec.FormatVersion, 5, 1, 2))
    ValueCodec.decode(truncated).asInstanceOf[Array[Byte]].toList shouldBe truncated.toByteArray.toList
    ValueCodec.decode(ByteString.EMPTY).asInstanceOf[Array[Byte]].length shouldBe 0

  private def hex(v: Any): String = ValueCodec.encode(v).toByteArray.map(b => f"${b & 0xff}%02x").mkString(" ")

  test("golden bytes"):
    hex(1L) shouldBe "01 05 80 00 00 00 00 00 00 01"
    hex(-1) shouldBe "01 04 7f ff ff ff"
    hex("a") shouldBe "01 0a 61"
    hex(true) shouldBe "01 01 01"
    hex(1.0) shouldBe "01 07 bf f0 00 00 00 00 00 00"
    hex(-1.0) shouldBe "01 07 40 0f ff ff ff ff ff ff"
    hex(jl(1, "a")) shouldBe "01 14 00 00 00 02 00 00 00 05 04 80 00 00 01 00 00 00 02 0a 61"

  test("malformed utf-8 in a string decodes raw"):
    val bad = ByteString.copyFrom(Array[Byte](ValueCodec.FormatVersion, 10, 0xc3.toByte, 0x28))
    ValueCodec.decode(bad).asInstanceOf[Array[Byte]].toList shouldBe bad.toByteArray.toList

  test("sets drop elements that are equal once normalised"):
    val s = new java.util.LinkedHashSet[Any](jl(0.0, -0.0))
    s.size shouldBe 2
    ValueCodec.encode(s) shouldBe ValueCodec.encode(Set(0.0))
    ValueCodec.encode(new java.util.LinkedHashSet[Any](jl(Double.NaN, java.lang.Double.longBitsToDouble(0x7ff8000000000123L))))
      .shouldBe(ValueCodec.encode(Set(Double.NaN)))
    roundTrip(s).asInstanceOf[java.util.Set[?]].size shouldBe 1

  test("map keys that collide after normalisation are refused"):
    val m = new java.util.LinkedHashMap[Any, Any]()
    m.put(0.0, "a")
    m.put(-0.0, "b")
    m.size shouldBe 2
    an[IllegalArgumentException] should be thrownBy ValueCodec.encode(m)
