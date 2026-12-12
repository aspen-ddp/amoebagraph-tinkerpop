package io.github.aspen_ddp.amoebagraph_tinkerpop

import io.github.aspen_ddp.amoebagraph.{Direction as AmoebaDirection, GraphId, IndexedElement}
import io.github.aspen_ddp.amoebagraph.error.VertexNotFound
import io.github.aspen_ddp.amoebagraph_tinkerpop.codec.{IdCodec, ValueCodec}
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.{Blocking, WalkIterator}
import org.apache.tinkerpop.gremlin.structure.{Direction, Edge, Graph, Vertex, VertexProperty}
import org.apache.tinkerpop.gremlin.structure.util.{ElementHelper, StringFactory}

import scala.concurrent.{ExecutionContext, Future}

/** A vertex handle: its id and label, bound to the graph. Every read and write goes through the calling thread's
  * transaction, so a handle sees whatever that transaction sees. A read of a vertex that is gone (removed in the
  * transaction, or committed as removed) fails as TinkerGraph's do, with an `IllegalStateException`. A write is
  * buffered as it is: one to a vertex that is gone fails the commit (`VertexNotFound`)
  */
final class AmoebaVertex(amoeba: AmoebaTinkerGraph, val gid: GraphId, vertexLabel: String) extends Vertex:

  private lazy val tinkerpopId: AnyRef = IdCodec.fromGraphId(gid)

  override def id(): AnyRef = tinkerpopId

  override def label(): String = vertexLabel

  override def graph(): Graph = amoeba

  /** Cardinality single only, and no meta-properties. A null value removes the key's property and returns the empty
    * property, as TinkerPop expects of a provider without null values
    */
  override def property[V](cardinality: VertexProperty.Cardinality, key: String, value: V,
                           keyValues: AnyRef*): VertexProperty[V] =
    ElementHelper.validateProperty(key, value)
    if keyValues.nonEmpty then
      throw VertexProperty.Exceptions.metaPropertiesNotSupported()
    if cardinality != null && cardinality != VertexProperty.Cardinality.single then
      throw VertexProperty.Exceptions.multiPropertiesNotSupported()
    val t = amoeba.gtx
    if value == null then
      AmoebaTinkerGraph.sized(t.removeVertexProperty(gid, key))
      amoeba.wrote()
      VertexProperty.empty[V]()
    else
      val encoded = ValueCodec.encode(value)
      amoeba.checkIndexedSize(IndexedElement.Vertex, vertexLabel, key, encoded)
      AmoebaTinkerGraph.sized(t.setVertexProperty(gid, key, encoded))
      amoeba.wrote()
      AmoebaVertexProperty(this, key, value)

  override def property[V](key: String): VertexProperty[V] =
    val t = amoeba.gtx
    read(t.vertexProperty(gid, key)) match
      case Some(bytes) => AmoebaVertexProperty(this, key, ValueCodec.decode(bytes).asInstanceOf[V])
      case None        => VertexProperty.empty[V]()

  override def properties[V](propertyKeys: String*): java.util.Iterator[VertexProperty[V]] =
    if propertyKeys.size == 1 then
      val p = property[V](propertyKeys.head)
      WalkIterator.ofSeq(if p.isPresent then Seq(p) else Seq())
    else
      val t = amoeba.gtx
      val wanted = propertyKeys.toSet
      val all = read(t.vertexProperties(gid))
      WalkIterator.ofSeq(all.toSeq.collect:
        case (key, bytes) if wanted.isEmpty || wanted(key) =>
          AmoebaVertexProperty(this, key, ValueCodec.decode(bytes).asInstanceOf[V]): VertexProperty[V]
      )

  /** Removes the vertex and its edges when the transaction commits */
  override def remove(): Unit =
    val t = amoeba.gtx
    AmoebaTinkerGraph.sized(t.removeVertex(gid))
    amoeba.wrote()

  /** Removes the key's property, if it has one, when the transaction commits */
  private[amoebagraph_tinkerpop] def removeProperty(key: String): Unit =
    val t = amoeba.gtx
    AmoebaTinkerGraph.sized(t.removeVertexProperty(gid, key))
    amoeba.wrote()

  /** Adds the edge from this vertex to `inVertex`. Both vertices are read in the transaction first: one that is
    * absent fails `AmoebaTinkerGraph.vertexNotFound`, as does a supplied edge id in use `edgeWithIdAlreadyExists`
    */
  override def addEdge(label: String, inVertex: Vertex, keyValues: AnyRef*): Edge =
    if inVertex == null then
      throw Graph.Exceptions.argumentCanNotBeNull("inVertex")
    ElementHelper.validateLabel(label)
    ElementHelper.legalPropertyKeyValueArray(keyValues*)
    val t = amoeba.gtx
    val inGid = IdCodec.toGraphId(inVertex.id()).getOrElse(
      throw AmoebaTinkerGraph.vertexNotFound(inVertex.id()))
    Seq(gid, inGid).foreach: end =>
      if Blocking.await(t.getVertex(end)).isEmpty then
        throw AmoebaTinkerGraph.vertexNotFound(IdCodec.fromGraphId(end))
    val suppliedId = ElementHelper.getIdValue(keyValues*)
    val edgeId =
      if suppliedId.isPresent then
        val id = IdCodec.toGraphId(suppliedId.get).getOrElse(
          throw Edge.Exceptions.userSuppliedIdsOfThisTypeNotSupported())
        if Blocking.await(t.getEdge(id)).isDefined then
          throw Graph.Exceptions.edgeWithIdAlreadyExists(suppliedId.get)
        id
      else
        IdCodec.generate()
    val properties = AmoebaTinkerGraph.properties(keyValues)
    properties.foreach((key, encoded) => amoeba.checkIndexedSize(IndexedElement.Edge, label, key, encoded))
    AmoebaTinkerGraph.sized(t.addEdge(edgeId, label, gid, inGid, properties))
    amoeba.wrote()
    AmoebaEdge(amoeba, io.github.aspen_ddp.amoebagraph.Edge(edgeId, label, gid, inGid))

  override def edges(direction: Direction, edgeLabels: String*): java.util.Iterator[Edge] =
    val t = amoeba.gtx
    WalkIterator[Edge](fn =>
      walk(t.foreachEdge(gid, AmoebaVertex.direction(direction), edgeLabels.toSet)(e => fn(AmoebaEdge(amoeba, e)))))

  /** The vertices at the other ends of the edges, one per edge: a self-loop gives this vertex, twice for `BOTH` */
  override def vertices(direction: Direction, edgeLabels: String*): java.util.Iterator[Vertex] =
    val t = amoeba.gtx
    WalkIterator[Vertex]: fn =>
      walk(t.foreachEdge(gid, AmoebaVertex.direction(direction), edgeLabels.toSet): e =>
        val other = if e.outId == gid then e.inId else e.outId
        t.getVertex(other).flatMap(found => found match
          case Some(v) => fn(AmoebaVertex(amoeba, v.id, v.label))
          case None    => Future.failed(AmoebaTinkerGraph.vertexNotFound(IdCodec.fromGraphId(other)))
        )(using ExecutionContext.parasitic))

  override def equals(other: Any): Boolean = ElementHelper.areEqual(this, other)

  override def hashCode(): Int = ElementHelper.hashCode(this)

  override def toString: String = StringFactory.vertexString(this)

  /** The read's value; the vertex being gone fails as a removed element */
  private def read[A](f: scala.concurrent.Future[A]): A =
    try Blocking.await(f)
    catch case _: VertexNotFound => throw AmoebaVertex.elementAlreadyRemoved(id())

  /** A walk of this vertex's edges; this vertex being gone fails it as a removed element, as `read` does */
  private def walk(f: Future[Unit]): Future[Unit] =
    f.recoverWith({
      case e: VertexNotFound if e.id == gid => Future.failed(AmoebaVertex.elementAlreadyRemoved(id()))
    })(using ExecutionContext.parasitic)

object AmoebaVertex:
  /** TinkerPop 3.8 has no `Element.Exceptions.elementAlreadyRemoved`: the exception and message TinkerGraph uses */
  def elementAlreadyRemoved(id: AnyRef): IllegalStateException =
    new IllegalStateException(s"Vertex with id $id was removed.")

  /** TinkerPop's direction as AmoebaGraph's */
  def direction(d: Direction): AmoebaDirection = d match
    case Direction.OUT  => AmoebaDirection.Out
    case Direction.IN   => AmoebaDirection.In
    case Direction.BOTH => AmoebaDirection.Both
