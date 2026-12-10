package io.github.aspen_ddp.amoebagraph_tinkerpop.codec

import io.github.aspen_ddp.amoebagraph.{GraphId, TypedId}
import io.github.aspen_ddp.amoebagraph_tinkerpop.RawId
import org.apache.tinkerpop.gremlin.structure.Element

import java.util.UUID

object IdCodec:
  /** Some for Byte, Short, Integer, Long (LongId), String (StringId), UUID (UuidId), RawId (its bytes), an Element (its
    * id, recursively); None for any other type
    */
  def toGraphId(id: Any): Option[GraphId] =
    id match
      case v: Byte    => Some(TypedId.LongId(v.toLong).toGraphId)
      case v: Short   => Some(TypedId.LongId(v.toLong).toGraphId)
      case v: Int     => Some(TypedId.LongId(v.toLong).toGraphId)
      case v: Long    => Some(TypedId.LongId(v).toGraphId)
      case v: String  => Some(TypedId.StringId(v).toGraphId)
      case v: UUID    => Some(TypedId.UuidId(v).toGraphId)
      case v: RawId   => Some(GraphId(v.bytes))
      case e: Element => toGraphId(e.id())
      case _          => None

  /** Long, String or UUID for what toGraphId makes; RawId for anything else (IntId, FloatId, DoubleId included) */
  def fromGraphId(id: GraphId): AnyRef =
    TypedId.decode(id) match
      case Some(TypedId.LongId(v))   => java.lang.Long.valueOf(v)
      case Some(TypedId.StringId(v)) => v
      case Some(TypedId.UuidId(v))   => v
      case _                         => RawId(id.bytes)

  def isSupported(id: Any): Boolean = toGraphId(id).isDefined

  def generate(): GraphId = TypedId.UuidId(UUID.randomUUID()).toGraphId
