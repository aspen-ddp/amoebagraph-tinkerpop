package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.IndexedElement
import io.github.aspen_ddp.amoebagraph.error.EdgeNotFound
import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.{IdCodec, ValueCodec}
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.{Blocking, WalkIterator}
import org.apache.tinkerpop.gremlin.structure.{Direction, Graph, Property, Vertex}
import org.apache.tinkerpop.gremlin.structure.util.{ElementHelper, StringFactory}

/** An edge handle: the edge as AmoebaGraph read it (its id, label and ends), bound to the graph. As for vertices,
  * every read and write goes through the calling thread's transaction. A read of an edge that is gone fails an
  * `IllegalStateException`, as TinkerGraph's do; a write is buffered as it is, and one to an edge that is gone fails
  * the commit (`EdgeNotFound`)
  */
final class AmoebaEdge(amoeba: AmoebaTinkerGraph, val edge: io.github.aspen_ddp.amoebagraph.Edge)
  extends org.apache.tinkerpop.gremlin.structure.Edge:

  private lazy val tinkerpopId: AnyRef = IdCodec.fromGraphId(edge.id)

  override def id(): AnyRef = tinkerpopId

  override def label(): String = edge.label

  override def graph(): Graph = amoeba

  /** The vertices at the ends: `OUT` its out vertex, `IN` its in vertex, `BOTH` the out vertex then the in vertex */
  override def vertices(direction: Direction): java.util.Iterator[Vertex] =
    val ends = direction match
      case Direction.OUT  => Seq(edge.outId)
      case Direction.IN   => Seq(edge.inId)
      case Direction.BOTH => Seq(edge.outId, edge.inId)
    val t = amoeba.gtx
    WalkIterator.ofSeq(ends.map: gid =>
      Blocking.await(t.getVertex(gid)) match
        case Some(v) => AmoebaVertex(amoeba, v.id, v.label): Vertex
        case None    => throw AmoebaTinkerGraph.vertexNotFound(IdCodec.fromGraphId(gid))
    )

  /** A null value removes the key's property and returns the empty property */
  override def property[V](key: String, value: V): Property[V] =
    ElementHelper.validateProperty(key, value)
    val t = amoeba.gtx
    if value == null then
      AmoebaTinkerGraph.sized(t.removeEdgeProperty(edge.id, key))
      amoeba.wrote()
      Property.empty[V]()
    else
      val encoded = ValueCodec.encode(value)
      amoeba.checkIndexedSize(IndexedElement.Edge, edge.label, key, encoded)
      AmoebaTinkerGraph.sized(t.setEdgeProperty(edge.id, key, encoded))
      amoeba.wrote()
      AmoebaProperty(this, key, value)

  override def property[V](key: String): Property[V] =
    read(amoeba.gtx.edgeProperty(edge.id, key)) match
      case Some(bytes) => AmoebaProperty(this, key, ValueCodec.decode(bytes).asInstanceOf[V])
      case None        => Property.empty[V]()

  override def properties[V](propertyKeys: String*): java.util.Iterator[Property[V]] =
    if propertyKeys.size == 1 then
      val p = property[V](propertyKeys.head)
      WalkIterator.ofSeq(if p.isPresent then Seq(p) else Seq())
    else
      val wanted = propertyKeys.toSet
      val all = read(amoeba.gtx.edgeProperties(edge.id))
      WalkIterator.ofSeq(all.toSeq.collect:
        case (key, bytes) if wanted.isEmpty || wanted(key) =>
          AmoebaProperty(this, key, ValueCodec.decode(bytes).asInstanceOf[V]): Property[V]
      )

  /** Removes the edge when the transaction commits */
  override def remove(): Unit =
    AmoebaTinkerGraph.sized(amoeba.gtx.removeEdge(edge.id))
    amoeba.wrote()

  private[amoebagraph_tinkerpop] def removeProperty(key: String): Unit =
    AmoebaTinkerGraph.sized(amoeba.gtx.removeEdgeProperty(edge.id, key))
    amoeba.wrote()

  override def equals(other: Any): Boolean = ElementHelper.areEqual(this, other)

  override def hashCode(): Int = ElementHelper.hashCode(this)

  override def toString: String = StringFactory.edgeString(this)

  /** The read's value; the edge being gone fails as a removed element */
  private def read[A](f: scala.concurrent.Future[A]): A =
    try Blocking.await(f)
    catch case _: EdgeNotFound => throw AmoebaEdge.elementAlreadyRemoved(id())

object AmoebaEdge:
  /** The exception and message TinkerGraph uses */
  def elementAlreadyRemoved(id: AnyRef): IllegalStateException =
    new IllegalStateException(s"Edge with id $id was removed.")
