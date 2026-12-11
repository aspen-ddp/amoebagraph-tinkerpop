package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import com.google.protobuf.ByteString
import io.github.aspen_ddp.amoebagraph.Bound
import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.ValueCodec
import org.apache.tinkerpop.gremlin.process.traversal.{Compare, Contains, P, Text}
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer
import org.apache.tinkerpop.gremlin.process.traversal.util.AndP
import org.apache.tinkerpop.gremlin.structure.T
import org.apache.tinkerpop.gremlin.util.NumberHelper

import java.math.{BigDecimal as JBigDecimal, BigInteger, RoundingMode}
import java.time.{OffsetDateTime, ZoneOffset}
import java.util.{Date, UUID}
import scala.jdk.CollectionConverters.*

/** How selective a probe is, best first */
enum ProbeKind:
  case Equality, BoundedRange, OpenRange

/** An exact stored value, or a range of stored values in unsigned byte order */
enum ProbePart:
  case Exact(value: ByteString)
  case Range(from: Option[Bound], to: Option[Bound])

/** Index lookups on one property key: every value its conditions accept lies in one of its parts, and no stored
  * value lies in two (a part per numeric type, or per value)
  */
final case class Probe(key: String, kind: ProbeKind, parts: Vector[ProbePart]):
  def covers(encoded: ByteString): Boolean = parts.exists(IndexProbe.partCovers(_, encoded))

/** A graph step's `has()` conditions as index probes over values stored with `ValueCodec` (see docs/Design.md,
  * "Property indexes"). The step re-tests every condition on what the index yields, so a probe need only be a
  * superset of what Gremlin accepts; a condition this cannot bound safely is not served.
  */
object IndexProbe:

  /** One probe per property key that some container can serve, in the order of the keys' first containers */
  def probes(containers: Seq[HasContainer]): Vector[Probe] =
    val onKeys = containers.filterNot(c => c.getKey == null || TokenKeys.contains(c.getKey))
    onKeys.map(_.getKey).distinct.toVector.flatMap: key =>
      val conditions = onKeys.filter(_.getKey == key).flatMap(c => predicates(c.getPredicate)).flatMap(condition)
      if conditions.isEmpty then
        None
      else
        val parts = conditions.map(_.parts).reduce(intersect)
        val shapes = conditions.map(_.shape).toSet
        val kind =
          if shapes.contains(Shape.Equality) then ProbeKind.Equality
          else if shapes.contains(Shape.Both) || (shapes.contains(Shape.Lower) && shapes.contains(Shape.Upper)) then
            ProbeKind.BoundedRange
          else ProbeKind.OpenRange
        Some(Probe(key, kind, parts))

  private val TokenKeys = Set(T.label, T.id, T.key, T.value).map(_.getAccessor)

  /** What a condition constrains: values equal to some, a lower bound, an upper bound, or both */
  private enum Shape:
    case Equality, Lower, Upper, Both

  private final case class Condition(shape: Shape, parts: Vector[ProbePart])

  private def predicates(p: P[?]): Seq[P[?]] =
    p match
      case and: AndP[?] => and.getPredicates.asScala.toSeq.flatMap(q => predicates(q))
      case _            => Seq(p)

  private def condition(p: P[?]): Option[Condition] =
    val value: Any = p.getValue
    p.getBiPredicate match
      case Compare.eq => equality(value).map(Condition(Shape.Equality, _))
      case Contains.within =>
        value match
          case values: java.util.Collection[?] =>
            val each = values.asScala.toVector.map(equality)
            if each.forall(_.isDefined) then Some(Condition(Shape.Equality, normalize(each.flatMap(_.get))))
            else None
          case _ => None
      case Compare.gt  => range(Op.Gt, value).map(Condition(Shape.Lower, _))
      case Compare.gte => range(Op.Gte, value).map(Condition(Shape.Lower, _))
      case Compare.lt  => range(Op.Lt, value).map(Condition(Shape.Upper, _))
      case Compare.lte => range(Op.Lte, value).map(Condition(Shape.Upper, _))
      case Text.startingWith =>
        value match
          case prefix: String if wellFormed(prefix) =>
            val from = ValueCodec.encode(prefix)
            Some(Condition(Shape.Both, Vector(ProbePart.Range(Some(Bound(from, true)), Some(Bound(from.concat(Ff),
              false))))))
          case _ => None
      case _ => None

  private enum Op:
    case Eq, Gt, Gte, Lt, Lte

  private val Ff = ByteString.copyFrom(Array(0xFF.toByte))

  // ---- per value type ----

  private def equality(value: Any): Option[Vector[ProbePart]] =
    value match
      case n: Number if isServedNumber(n) => Some(numberParts(Op.Eq, n))
      case _: String | _: UUID | _: java.lang.Boolean => Some(Vector(ProbePart.Exact(ValueCodec.encode(value))))
      case d: Date if d.getClass == classOf[Date] => Some(Vector(ProbePart.Exact(ValueCodec.encode(d))))
      case t: OffsetDateTime => Some(Vector(ProbePart.Range(Some(Bound(spanStart(t), true)),
        Some(Bound(spanEnd(t), true)))))
      case _ => None

  private def range(op: Op, value: Any): Option[Vector[ProbePart]] =
    value match
      case n: Number if isServedNumber(n) => Some(numberParts(op, n))
      case s: String => Some(Vector(stringRange(op, s)))
      case d: Date if d.getClass == classOf[Date] =>
        Some(Vector(tagRange(ValueCodec.TagDate, op, ValueCodec.encode(d))))
      case t: OffsetDateTime =>
        // The instant's whole span of offsets lies within the bounds
        val tag = ValueCodec.TagOffsetDateTime
        Some(Vector(op match
          case Op.Gt | Op.Gte => ProbePart.Range(Some(Bound(spanStart(t), true)), Some(tagEnd(tag)))
          case _              => ProbePart.Range(Some(tagStart(tag)), Some(Bound(spanEnd(t), true)))
        ))
      case _ => None

  private def tagStart(tag: Byte): Bound = Bound(ByteString.copyFrom(Array(ValueCodec.FormatVersion, tag)), true)

  private def tagEnd(tag: Byte): Bound =
    Bound(ByteString.copyFrom(Array(ValueCodec.FormatVersion, (tag + 1).toByte)), false)

  /** A range of one tag, whose values order as their encodings */
  private def tagRange(tag: Byte, op: Op, encoded: ByteString): ProbePart =
    op match
      case Op.Gt | Op.Gte => ProbePart.Range(Some(Bound(encoded, op == Op.Gte)), Some(tagEnd(tag)))
      case _              => ProbePart.Range(Some(tagStart(tag)), Some(Bound(encoded, op == Op.Lte)))

  // OffsetDateTime: Gremlin orders by instant, then local time; its encoding (instant, then offset) spans each instant
  private def spanStart(t: OffsetDateTime): ByteString =
    ValueCodec.encodeOffsetDateTime(t.toEpochSecond, t.getNano, ZoneOffset.MIN.getTotalSeconds)

  private def spanEnd(t: OffsetDateTime): ByteString =
    ValueCodec.encodeOffsetDateTime(t.toEpochSecond, t.getNano, ZoneOffset.MAX.getTotalSeconds)

  // Strings: Gremlin orders by String.compareTo (UTF-16 units), the encoding by code point (UTF-8). They agree on
  // strings of characters below U+D800, so a bound is cut at its first character at or above U+D800, widening it.
  private def stringRange(op: Op, s: String): ProbePart =
    val cut = s.indexWhere(_ >= '\uD800')
    val tag = ValueCodec.TagString
    op match
      case Op.Gt | Op.Gte =>
        val from =
          if cut < 0 then Bound(ValueCodec.encode(s), op == Op.Gte)
          else Bound(ValueCodec.encode(s.substring(0, cut)), true)
        ProbePart.Range(Some(from), Some(tagEnd(tag)))
      case _ =>
        val to =
          if cut < 0 then Bound(ValueCodec.encode(s), op == Op.Lte)
          else Bound(ValueCodec.encode(s.substring(0, cut)).concat(Ff), false)
        ProbePart.Range(Some(tagStart(tag)), Some(to))

  /** No unpaired surrogate, which UTF-8 cannot encode */
  private def wellFormed(s: String): Boolean =
    var i = 0
    var ok = true
    while ok && i < s.length do
      val c = s.charAt(i)
      if Character.isHighSurrogate(c) then
        ok = i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))
        i += 2
      else
        ok = !Character.isLowSurrogate(c)
        i += 1
    ok

  // ---- numbers ----
  //
  // Gremlin compares numbers of different types in their common type (NumberHelper.compare): an Integer and a Float
  // as floats, a Long and a Float or Double as doubles, anything and a BigDecimal (or a BigInteger and a Float or
  // Double) as BigDecimals, a Float or Double converted through its decimal string. Each conversion is monotonic, so
  // the stored values of one type a condition accepts are an interval of that type, found below by binary search
  // with NumberHelper.compare itself. NaN is never accepted, on either side.

  private val ServedNumbers: Set[Class[?]] = Set(classOf[java.lang.Byte], classOf[java.lang.Short],
    classOf[java.lang.Integer], classOf[java.lang.Long], classOf[java.lang.Float], classOf[java.lang.Double],
    classOf[BigInteger], classOf[JBigDecimal])

  private def isServedNumber(n: Number): Boolean = ServedNumbers.contains(n.getClass)

  /** The stored values of a type with a fixed range, as consecutive indexes (floating point: -0.0 and NaN left out) */
  private final case class Domain(tag: Byte, min: Long, max: Long, value: Long => Number)

  private val FloatInfinity: Long = java.lang.Float.floatToIntBits(Float.PositiveInfinity).toLong
  private val DoubleInfinity: Long = java.lang.Double.doubleToLongBits(Double.PositiveInfinity)

  private val Domains: Vector[Domain] = Vector(
    Domain(ValueCodec.TagByte, Byte.MinValue, Byte.MaxValue, i => java.lang.Byte.valueOf(i.toByte)),
    Domain(ValueCodec.TagShort, Short.MinValue, Short.MaxValue, i => java.lang.Short.valueOf(i.toShort)),
    Domain(ValueCodec.TagInt, Int.MinValue, Int.MaxValue, i => Integer.valueOf(i.toInt)),
    Domain(ValueCodec.TagLong, Long.MinValue, Long.MaxValue, i => java.lang.Long.valueOf(i)),
    Domain(ValueCodec.TagFloat, -FloatInfinity, FloatInfinity, i =>
      val f = java.lang.Float.intBitsToFloat(math.abs(i).toInt)
      java.lang.Float.valueOf(if i < 0 then -f else f)
    ),
    Domain(ValueCodec.TagDouble, -DoubleInfinity, DoubleInfinity, i =>
      val d = java.lang.Double.longBitsToDouble(math.abs(i))
      java.lang.Double.valueOf(if i < 0 then -d else d)
    )
  )

  private def isNaN(n: Number): Boolean = NumberHelper.isNaN(n)

  private def isInfinite(n: Number): Boolean =
    n match
      case f: java.lang.Float  => f.isInfinite
      case d: java.lang.Double => d.isInfinite
      case _                   => false

  private def numberParts(op: Op, v: Number): Vector[ProbePart] =
    if isNaN(v) then Vector.empty
    else Domains.flatMap(d => domainPart(d, op, v)) ++ bigIntegerPart(op, v) ++ bigDecimalPart(op, v)

  private def domainPart(d: Domain, op: Op, v: Number): Option[ProbePart] =
    def cmp(i: Long): Int = NumberHelper.compare(d.value(i), v)
    // The first index at or above (above, if strict) v
    def first(strict: Boolean): Option[Long] = firstWhere(d.min, d.max, i => if strict then cmp(i) > 0 else cmp(i) >= 0)
    def before(i: Option[Long]): Option[Long] = i match
      case None                => Some(d.max)
      case Some(x) if x > d.min => Some(x - 1)
      case Some(_)             => None
    val interval: Option[(Long, Long)] = op match
      case Op.Eq  => for lo <- first(false); hi <- before(first(true)) if lo <= hi yield (lo, hi)
      case Op.Gt  => first(true).map(lo => (lo, d.max))
      case Op.Gte => first(false).map(lo => (lo, d.max))
      case Op.Lt  => before(first(false)).map(hi => (d.min, hi))
      case Op.Lte => before(first(true)).map(hi => (d.min, hi))
    interval.map: (lo, hi) =>
      if lo == hi then ProbePart.Exact(ValueCodec.encode(d.value(lo)))
      else ProbePart.Range(Some(Bound(ValueCodec.encode(d.value(lo)), true)),
        Some(Bound(ValueCodec.encode(d.value(hi)), true)))

  /** The first index in [lo, hi] where `p`, monotonic from false to true, holds */
  private def firstWhere(lo: Long, hi: Long, p: Long => Boolean): Option[Long] =
    if !p(hi) then None
    else
      var l = lo
      var h = hi
      while l < h do
        val mid = l + ((h - l) >>> 1)
        if p(mid) then h = mid else l = mid + 1
      Some(l)

  /** As Gremlin converts a number to BigDecimal (NumberHelper.bigDecimalValue) */
  private def bigDecimalValue(v: Number): JBigDecimal =
    v match
      case d: JBigDecimal      => d
      case b: BigInteger       => new JBigDecimal(b)
      case f: java.lang.Float  => new JBigDecimal(f.toString)
      case d: java.lang.Double => JBigDecimal.valueOf(d)
      case _                   => JBigDecimal.valueOf(v.longValue())

  /** The most digits of an integer bound formed from a BigDecimal predicate value */
  private val MaxBoundDigits = 10000

  /** BigIntegers compare exactly with integers, and as BigDecimals with the rest: exact bounds */
  private def bigIntegerPart(op: Op, v: Number): Option[ProbePart] =
    val tag = ValueCodec.TagBigInteger
    val whole = Some(ProbePart.Range(Some(tagStart(tag)), Some(tagEnd(tag))))
    if isInfinite(v) then
      val positive = v.doubleValue() > 0
      op match
        case Op.Eq          => None
        case Op.Gt | Op.Gte => if positive then None else whole
        case Op.Lt | Op.Lte => if positive then whole else None
    else
      val d = bigDecimalValue(v)
      val exponent = d.precision.toLong - d.scale - 1
      if d.signum != 0 && exponent > MaxBoundDigits then
        // An integer this long costs too much to form, and could still be stored: the whole tag
        return whole
      // Below 1 in magnitude, floor and ceiling follow from the sign alone (setScale would form 10^scale)
      val (floor, ceil) =
        if d.signum == 0 then (BigInteger.ZERO, BigInteger.ZERO)
        else if exponent < 0 then
          if d.signum < 0 then (BigInteger.ONE.negate, BigInteger.ZERO) else (BigInteger.ZERO, BigInteger.ONE)
        else
          (d.setScale(0, RoundingMode.FLOOR).toBigIntegerExact, d.setScale(0, RoundingMode.CEILING).toBigIntegerExact)
      def from(b: BigInteger) = Some(ProbePart.Range(Some(Bound(ValueCodec.encode(b), true)), Some(tagEnd(tag))))
      def to(b: BigInteger) = Some(ProbePart.Range(Some(tagStart(tag)), Some(Bound(ValueCodec.encode(b), true))))
      op match
        case Op.Eq  => if floor == ceil then Some(ProbePart.Exact(ValueCodec.encode(floor))) else None
        case Op.Gt  => from(floor.add(BigInteger.ONE))
        case Op.Gte => from(ceil)
        case Op.Lt  => to(ceil.subtract(BigInteger.ONE))
        case Op.Lte => to(floor)

  /** BigDecimal's encoding is canonical but not ordered: equality is exact, a range takes the whole tag */
  private def bigDecimalPart(op: Op, v: Number): Option[ProbePart] =
    op match
      case Op.Eq if isInfinite(v) => None
      case Op.Eq                  =>
        // A value whose canonical scale overflows an Int has no encoding, as has any value equal to it
        try Some(ProbePart.Exact(ValueCodec.encode(bigDecimalValue(v))))
        catch case _: ArithmeticException => None
      case _ =>
        val tag = ValueCodec.TagBigDecimal
        Some(ProbePart.Range(Some(tagStart(tag)), Some(tagEnd(tag))))

  // ---- combining parts ----

  private def compareBytes(a: ByteString, b: ByteString): Int =
    ByteString.unsignedLexicographicalComparator.compare(a, b)

  private[strategy] def partCovers(part: ProbePart, encoded: ByteString): Boolean =
    part match
      case ProbePart.Exact(v) => v == encoded
      case ProbePart.Range(from, to) =>
        from.forall(b => { val c = compareBytes(encoded, b.value); c > 0 || (c == 0 && b.inclusive) }) &&
          to.forall(b => { val c = compareBytes(encoded, b.value); c < 0 || (c == 0 && b.inclusive) })

  private def higherLower(a: Option[Bound], b: Option[Bound]): Option[Bound] =
    (a, b) match
      case (None, _) => b
      case (_, None) => a
      case (Some(x), Some(y)) =>
        val c = compareBytes(x.value, y.value)
        if c > 0 then a else if c < 0 then b else Some(Bound(x.value, x.inclusive && y.inclusive))

  private def lowerUpper(a: Option[Bound], b: Option[Bound]): Option[Bound] =
    (a, b) match
      case (None, _) => b
      case (_, None) => a
      case (Some(x), Some(y)) =>
        val c = compareBytes(x.value, y.value)
        if c < 0 then a else if c > 0 then b else Some(Bound(x.value, x.inclusive && y.inclusive))

  private def lowerLower(a: Option[Bound], b: Option[Bound]): Option[Bound] =
    (a, b) match
      case (None, _) | (_, None) => None
      case (Some(x), Some(y)) =>
        val c = compareBytes(x.value, y.value)
        if c < 0 then a else if c > 0 then b else Some(Bound(x.value, x.inclusive || y.inclusive))

  private def higherUpper(a: Option[Bound], b: Option[Bound]): Option[Bound] =
    (a, b) match
      case (None, _) | (_, None) => None
      case (Some(x), Some(y)) =>
        val c = compareBytes(x.value, y.value)
        if c > 0 then a else if c < 0 then b else Some(Bound(x.value, x.inclusive || y.inclusive))

  private def nonEmpty(from: Option[Bound], to: Option[Bound]): Boolean =
    (from, to) match
      case (Some(f), Some(t)) =>
        val c = compareBytes(f.value, t.value)
        c < 0 || (c == 0 && f.inclusive && t.inclusive)
      case _ => true

  private def intersectPart(a: ProbePart, b: ProbePart): Option[ProbePart] =
    (a, b) match
      case (ProbePart.Exact(x), _) => Option.when(partCovers(b, x))(a)
      case (_, ProbePart.Exact(y)) => Option.when(partCovers(a, y))(b)
      case (ProbePart.Range(f1, t1), ProbePart.Range(f2, t2)) =>
        val from = higherLower(f1, f2)
        val to = lowerUpper(t1, t2)
        Option.when(nonEmpty(from, to))(ProbePart.Range(from, to))

  private def intersect(a: Vector[ProbePart], b: Vector[ProbePart]): Vector[ProbePart] =
    normalize(for x <- a; y <- b; z <- intersectPart(x, y) yield z)

  /** Overlapping ranges merged, exact values in a range or repeated dropped: no stored value lies in two parts */
  private def normalize(parts: Vector[ProbePart]): Vector[ProbePart] =
    val ranges = parts.collect { case r: ProbePart.Range => r }.foldLeft(Vector.empty[ProbePart.Range]): (acc, r) =>
      val (overlapping, rest) = acc.partition(o => intersectPart(o, r).isDefined)
      rest :+ overlapping.foldLeft(r)((m, o) =>
        ProbePart.Range(lowerLower(m.from, o.from), higherUpper(m.to, o.to)))
    val exacts = parts.collect { case e: ProbePart.Exact => e }.distinct
      .filterNot(e => ranges.exists(r => partCovers(r, e.value)))
    (exacts ++ ranges).sortWith((x, y) => compareBytes(start(x), start(y)) < 0)

  private def start(p: ProbePart): ByteString =
    p match
      case ProbePart.Exact(v)          => v
      case ProbePart.Range(Some(f), _) => f.value
      case ProbePart.Range(None, _)    => ByteString.EMPTY
