package io.github.aspen_ddp.amoebagraph_tinkerpop

import org.apache.tinkerpop.gremlin.structure.{Element, Property}
import org.apache.tinkerpop.gremlin.structure.util.{ElementHelper, StringFactory}

/** An edge's property, with the value it had when read or set */
final class AmoebaProperty[V](edge: AmoebaEdge, propertyKey: String, propertyValue: V) extends Property[V]:

  override def key(): String = propertyKey

  override def value(): V = propertyValue

  override def isPresent: Boolean = true

  override def element(): Element = edge

  /** Removes the edge's property of this key when the transaction commits */
  override def remove(): Unit = edge.removeProperty(propertyKey)

  override def equals(other: Any): Boolean = ElementHelper.areEqual(this, other)

  override def hashCode(): Int = ElementHelper.hashCode(this)

  override def toString: String = StringFactory.propertyString(this)
