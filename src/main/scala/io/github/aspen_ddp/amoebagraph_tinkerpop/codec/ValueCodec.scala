package io.github.aspen_ddp.amoebagraph_tinkerpop.codec

import com.google.protobuf.ByteString
import org.apache.tinkerpop.gremlin.structure.Property

import java.io.ByteArrayOutputStream
import java.math.{BigDecimal as JBigDecimal, BigInteger}
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import java.util.{Arrays, Date, UUID}
import scala.jdk.CollectionConverters.*

/** The stored format of property values: byte 0 is FormatVersion, byte 1 the tag, then the payload (see docs/Design.md,
  * "Property values"). Equal values always encode to equal bytes, and the scalar encodings other than BigDecimal order
  * by unsigned byte comparison as the values order.
  */
object ValueCodec:
  val FormatVersion: Byte = 1

  private val TagBoolean: Byte = 1
  private[amoebagraph_tinkerpop] val TagByte: Byte = 2
  private[amoebagraph_tinkerpop] val TagShort: Byte = 3
  private[amoebagraph_tinkerpop] val TagInt: Byte = 4
  private[amoebagraph_tinkerpop] val TagLong: Byte = 5
  private[amoebagraph_tinkerpop] val TagFloat: Byte = 6
  private[amoebagraph_tinkerpop] val TagDouble: Byte = 7
  private[amoebagraph_tinkerpop] val TagBigInteger: Byte = 8
  private[amoebagraph_tinkerpop] val TagBigDecimal: Byte = 9
  private[amoebagraph_tinkerpop] val TagString: Byte = 10
  private val TagUuid: Byte = 11
  private[amoebagraph_tinkerpop] val TagDate: Byte = 12
  private[amoebagraph_tinkerpop] val TagOffsetDateTime: Byte = 13
  private val TagBytes: Byte = 14
  private val TagList: Byte = 20
  private val TagSet: Byte = 21
  private val TagMap: Byte = 22

  private val CanonicalNaNDouble = java.lang.Double.doubleToLongBits(Double.NaN)
  private val CanonicalNaNFloat = java.lang.Float.floatToIntBits(Float.NaN)

  def isSupported(value: Any): Boolean =
    try
      encodeBody(value)
      true
    catch case _: IllegalArgumentException => false

  /** Fails IllegalArgumentException for an unsupported type, null included */
  def encode(value: Any): ByteString =
    val body = encodeBody(value)
    val out = new Array[Byte](body.length + 1)
    out(0) = FormatVersion
    System.arraycopy(body, 0, out, 1, body.length)
    ByteString.copyFrom(out)

  /** A value not in this format (no version byte, unknown tag, malformed) decodes as its raw Array[Byte]. Collections
    * decode as java.util.List, Set (insertion ordered, in encoded order) and Map.
    */
  def decode(bytes: ByteString): AnyRef =
    val raw = bytes.toByteArray
    try
      if raw.length >= 2 && raw(0) == FormatVersion then decodeBody(raw, 1, raw.length)
      else raw
    catch case _: RuntimeException => raw

  // ---- encoding ----

  private def unsupported(value: Any): Nothing =
    if value == null then throw new IllegalArgumentException("Property value can not be null")
    else throw Property.Exceptions.dataTypeOfPropertyValueNotSupported(value)

  private def tagged(tag: Byte, payload: Array[Byte]): Array[Byte] =
    val out = new Array[Byte](payload.length + 1)
    out(0) = tag
    System.arraycopy(payload, 0, out, 1, payload.length)
    out

  private def bb(n: Int): ByteBuffer = ByteBuffer.allocate(n)

  private def longPayload(v: Long): Array[Byte] = bb(8).putLong(v ^ Long.MinValue).array()
  private def intPayload(v: Int): Array[Byte] = bb(4).putInt(v ^ Int.MinValue).array()

  private def bigIntegerPayload(v: BigInteger): Array[Byte] =
    val sign = v.signum()
    var mag = v.abs().toByteArray
    if mag.length > 1 && mag(0) == 0 then mag = Arrays.copyOfRange(mag, 1, mag.length)
    if sign == 0 then mag = Array.emptyByteArray
    var len = bb(4).putInt(mag.length).array()
    if sign < 0 then
      mag = mag.map(b => (~b).toByte)
      len = len.map(b => (~b).toByte)
    val out = new Array[Byte](1 + 4 + mag.length)
    out(0) = (sign + 1).toByte
    System.arraycopy(len, 0, out, 1, 4)
    System.arraycopy(mag, 0, out, 5, mag.length)
    out

  private def encodeBody(value: Any): Array[Byte] =
    value match
      case null            => unsupported(value)
      case v: Boolean      => tagged(TagBoolean, Array[Byte](if v then 1 else 0))
      case v: Byte         => tagged(TagByte, Array[Byte]((v ^ 0x80).toByte))
      case v: Short        => tagged(TagShort, bb(2).putShort((v ^ Short.MinValue).toShort).array())
      case v: Int          => tagged(TagInt, intPayload(v))
      case v: Long         => tagged(TagLong, longPayload(v))
      case v: Float        =>
        val bits =
          if v.isNaN then CanonicalNaNFloat
          else if v == 0.0f then 0
          else java.lang.Float.floatToRawIntBits(v)
        tagged(TagFloat, bb(4).putInt(if bits < 0 then ~bits else bits ^ Int.MinValue).array())
      case v: Double       =>
        val bits =
          if v.isNaN then CanonicalNaNDouble
          else if v == 0.0 then 0L
          else java.lang.Double.doubleToRawLongBits(v)
        tagged(TagDouble, bb(8).putLong(if bits < 0 then ~bits else bits ^ Long.MinValue).array())
      case v: BigInteger   => tagged(TagBigInteger, bigIntegerPayload(v))
      case v: BigInt       => tagged(TagBigInteger, bigIntegerPayload(v.bigInteger))
      case v: JBigDecimal  => encodeBigDecimal(v)
      case v: BigDecimal   => encodeBigDecimal(v.bigDecimal)
      case v: String       => tagged(TagString, v.getBytes(StandardCharsets.UTF_8))
      case v: UUID         =>
        tagged(TagUuid, bb(16).putLong(v.getMostSignificantBits ^ Long.MinValue)
          .putLong(v.getLeastSignificantBits ^ Long.MinValue).array())
      case v: Date         => tagged(TagDate, longPayload(v.getTime))
      case v: OffsetDateTime =>
        tagged(TagOffsetDateTime, offsetDateTimePayload(v.toEpochSecond, v.getNano, v.getOffset.getTotalSeconds))
      case v: Array[Byte]  => tagged(TagBytes, v.clone())
      case v: java.util.List[?]  => encodeSeq(TagList, v.asScala.toList.map(nested))
      case v: java.util.Set[?]   => encodeSeq(TagSet, canonicalSet(v.asScala.toList.map(nested)))
      case v: java.util.Map[?, ?] => encodeMap(v.asScala.toList)
      case v: scala.collection.Seq[?] => encodeSeq(TagList, v.toList.map(nested))
      case v: scala.collection.Set[?] => encodeSeq(TagSet, canonicalSet(v.toList.map(nested)))
      case v: scala.collection.Map[?, ?] => encodeMap(v.toList)
      case _               => unsupported(value)

  private def offsetDateTimePayload(epochSecond: Long, nano: Int, offsetSeconds: Int): Array[Byte] =
    bb(16).putLong(epochSecond ^ Long.MinValue).putInt(nano).putInt(offsetSeconds ^ Int.MinValue).array()

  /** The encoding of an OffsetDateTime of this instant and offset, also where no OffsetDateTime can hold them (an
    * instant at the edge of its range with an extreme offset)
    */
  private[amoebagraph_tinkerpop] def encodeOffsetDateTime(epochSecond: Long, nano: Int,
      offsetSeconds: Int): ByteString =
    val body = tagged(TagOffsetDateTime, offsetDateTimePayload(epochSecond, nano, offsetSeconds))
    ByteString.copyFrom(Array(FormatVersion) ++ body)

  private def encodeBigDecimal(v: JBigDecimal): Array[Byte] =
    val s = if v.signum() == 0 then JBigDecimal.ZERO else v.stripTrailingZeros()
    tagged(TagBigDecimal, bb(4).putInt(s.scale()).array() ++ bigIntegerPayload(s.unscaledValue()))

  private def nested(value: Any): Array[Byte] = encodeBody(value)

  private def compare(a: Array[Byte], b: Array[Byte]): Int = Arrays.compareUnsigned(a, b)

  /** Sorted by encoded bytes with duplicates dropped, as elements equal after normalisation (0.0 and -0.0) collapse */
  private def canonicalSet(items: List[Array[Byte]]): List[Array[Byte]] =
    val sorted = items.sortWith((a, b) => compare(a, b) < 0)
    sorted.foldRight(List.empty[Array[Byte]]):
      case (e, acc @ (next :: _)) if Arrays.equals(e, next) => acc
      case (e, acc)                                         => e :: acc

  private def encodeSeq(tag: Byte, encoded: List[Array[Byte]]): Array[Byte] =
    withElements(tag, encoded.size, encoded)

  private def encodeMap(entries: List[(Any, Any)]): Array[Byte] =
    val encoded = entries.map((k, v) => (nested(k), nested(v)))
    val sorted = encoded.sortWith((a, b) =>
      val c = compare(a._1, b._1)
      if c != 0 then c < 0 else compare(a._2, b._2) < 0
    )
    for (a, b) <- sorted.zip(sorted.drop(1)) do
      if Arrays.equals(a._1, b._1) then
        throw new IllegalArgumentException("Map keys that encode equally cannot be stored in one map")
    withElements(TagMap, sorted.size, sorted.flatMap((k, v) => List(k, v)))

  private def withElements(tag: Byte, count: Int, elements: List[Array[Byte]]): Array[Byte] =
    val out = new ByteArrayOutputStream()
    out.write(tag)
    out.write(bb(4).putInt(count).array())
    for e <- elements do
      out.write(bb(4).putInt(e.length).array())
      out.write(e)
    out.toByteArray

  // ---- decoding ----

  private def invert(a: Array[Byte]): Array[Byte] = a.map(b => (~b).toByte)

  private def bigIntegerFrom(buf: ByteBuffer): BigInteger =
    val sign = buf.get() - 1
    val lenBytes = new Array[Byte](4)
    buf.get(lenBytes)
    val len = ByteBuffer.wrap(if sign < 0 then invert(lenBytes) else lenBytes).getInt
    require(sign >= -1 && sign <= 1 && len >= 0 && len <= buf.remaining())
    var mag = new Array[Byte](len)
    buf.get(mag)
    if sign < 0 then mag = invert(mag)
    require((sign == 0) == (len == 0))
    new BigInteger(sign, mag)

  private def decodeBody(raw: Array[Byte], from: Int, to: Int): AnyRef =
    val tag = raw(from)
    val buf = ByteBuffer.wrap(raw, from + 1, to - from - 1)
    val result: AnyRef = tag match
      case TagBoolean =>
        val b = buf.get()
        require(b == 0 || b == 1)
        java.lang.Boolean.valueOf(b == 1)
      case TagByte  => java.lang.Byte.valueOf((buf.get() ^ 0x80).toByte)
      case TagShort => java.lang.Short.valueOf((buf.getShort() ^ Short.MinValue).toShort)
      case TagInt   => java.lang.Integer.valueOf(buf.getInt() ^ Int.MinValue)
      case TagLong  => java.lang.Long.valueOf(buf.getLong() ^ Long.MinValue)
      case TagFloat =>
        val n = buf.getInt()
        java.lang.Float.valueOf(java.lang.Float.intBitsToFloat(if n < 0 then n ^ Int.MinValue else ~n))
      case TagDouble =>
        val n = buf.getLong()
        java.lang.Double.valueOf(java.lang.Double.longBitsToDouble(if n < 0 then n ^ Long.MinValue else ~n))
      case TagBigInteger => bigIntegerFrom(buf)
      case TagBigDecimal =>
        val scale = buf.getInt()
        new JBigDecimal(bigIntegerFrom(buf), scale)
      case TagString =>
        val b = new Array[Byte](buf.remaining())
        buf.get(b)
        try
          StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)).toString
        catch case e: CharacterCodingException => throw new IllegalArgumentException("malformed UTF-8", e)
      case TagUuid => new UUID(buf.getLong() ^ Long.MinValue, buf.getLong() ^ Long.MinValue)
      case TagDate => new Date(buf.getLong() ^ Long.MinValue)
      case TagOffsetDateTime =>
        val sec = buf.getLong() ^ Long.MinValue
        val nano = buf.getInt()
        val off = buf.getInt() ^ Int.MinValue
        OffsetDateTime.ofInstant(Instant.ofEpochSecond(sec, nano), ZoneOffset.ofTotalSeconds(off))
      case TagBytes =>
        val b = new Array[Byte](buf.remaining())
        buf.get(b)
        b
      case TagList =>
        val l = new java.util.ArrayList[AnyRef]()
        readElements(buf, raw, 1)(e => l.add(e(0)))
        l
      case TagSet =>
        val s = new java.util.LinkedHashSet[AnyRef]()
        readElements(buf, raw, 1)(e => s.add(e(0)))
        s
      case TagMap =>
        val m = new java.util.LinkedHashMap[AnyRef, AnyRef]()
        readElements(buf, raw, 2)(e => m.put(e(0), e(1)))
        m
      case _ => throw new IllegalArgumentException("unknown tag")
    require(!buf.hasRemaining)
    result

  private def readElements(buf: ByteBuffer, raw: Array[Byte], per: Int)(add: Array[AnyRef] => Unit): Unit =
    val count = buf.getInt()
    require(count >= 0)
    for _ <- 0 until count do
      val e = new Array[AnyRef](per)
      for i <- 0 until per do
        val len = buf.getInt()
        require(len >= 1 && len <= buf.remaining())
        val start = buf.position()
        e(i) = decodeBody(raw, start, start + len)
        buf.position(start + len)
      add(e)
