package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.tinkerpop.gremlin.structure.{Property, Vertex, VertexProperty}
import org.apache.tinkerpop.gremlin.structure.util.{ElementHelper, StringFactory}

import java.util.Collections

/** A vertex's property of one key (cardinality single), with the value it had when read or set. It has no
  * meta-properties. Its id is the list of its vertex's id and its key, unique as a vertex has one property per key, and
  * of types every TinkerPop serializer carries
  */
final class AmoebaVertexProperty[V](vertex: AmoebaVertex, propertyKey: String, propertyValue: V)
  extends VertexProperty[V]:

  /** An `ArrayList`: Gryo registers it, and not the JDK's immutable lists */
  override def id(): AnyRef = java.util.ArrayList[AnyRef](java.util.Arrays.asList(vertex.id(), propertyKey))

  override def key(): String = propertyKey

  override def value(): V = propertyValue

  override def isPresent: Boolean = true

  override def element(): Vertex = vertex

  /** Removes the vertex's property of this key when the transaction commits */
  override def remove(): Unit = vertex.removeProperty(propertyKey)

  override def properties[U](propertyKeys: String*): java.util.Iterator[Property[U]] = Collections.emptyIterator()

  override def property[U](key: String, value: U): Property[U] =
    throw VertexProperty.Exceptions.metaPropertiesNotSupported()

  override def equals(other: Any): Boolean = ElementHelper.areEqual(this, other)

  override def hashCode(): Int = ElementHelper.hashCode(this: org.apache.tinkerpop.gremlin.structure.Element)

  override def toString: String = StringFactory.propertyString(this)
