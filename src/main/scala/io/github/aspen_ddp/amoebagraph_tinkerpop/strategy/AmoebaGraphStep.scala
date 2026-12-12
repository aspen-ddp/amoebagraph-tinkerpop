package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import io.github.aspen_ddp.amoebagraph.{IndexState, IndexedElement}
import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
import io.github.aspen_ddp.amoebagraph_tinkerpop.impl.Blocking
import org.apache.tinkerpop.gremlin.process.traversal.Compare
import org.apache.tinkerpop.gremlin.process.traversal.Contains
import org.apache.tinkerpop.gremlin.process.traversal.step.{HasContainerHolder, Profiling}
import org.apache.tinkerpop.gremlin.process.traversal.step.map.{GraphStep, GraphStepContract}
import org.apache.tinkerpop.gremlin.process.traversal.step.util.HasContainer
import org.apache.tinkerpop.gremlin.process.traversal.util.{AndP, MutableMetrics}
import org.apache.tinkerpop.gremlin.process.traversal.P
import org.apache.tinkerpop.gremlin.structure.{Element, T, Vertex}
import org.apache.tinkerpop.gremlin.structure.util.{CloseableIterator, StringFactory}

import scala.jdk.CollectionConverters.*

/** A graph step (`g.V()`, `g.E()`) with the `has` steps that followed it folded in, as TinkerGraph's `TinkerGraphStep`.
  *
  * Its iterator: with ids, the elements of those ids; else, if a folded container is on `T.label` with `eq` or
  * `within`, its labels one after another, each from a Ready property index on a key the containers probe
  * (`IndexProbe`, `IndexPlan`) or by its label walk; else, if a probed key has a Ready index on some label, the
  * graph's labels that every container on `T.label` admits, as for those; else the full walk. Every folded container
  * still filters what the iterator yields. Profiled, its metrics carry the plan run as annotation `amoebagraph`. The iterator is a lazy
  * `CloseableIterator` over the walk, so a traversal that stops early (`limit()`) ends the walk: closing the step
  * closes it, and a step reset or re-run closes the one before. A clone owns its own walk and never closes the
  * original's
  */
final class AmoebaGraphStep[S, E <: Element](original: GraphStepContract[S, E])
  extends GraphStep[S, E](original.getTraversal, original.getReturnClass, original.isStartStep,
    Option(original.getIds).getOrElse(Array.empty[AnyRef])*)
  with HasContainerHolder[S, E] with Profiling with AutoCloseable:

  if original.getIds == null then
    ids = null
  original.getLabels.asScala.foreach(addLabel)

  // Vars for `clone`, which gives the copy its own
  private var hasContainers = new java.util.ArrayList[HasContainer]()
  // The iterator last supplied, closed when the next is supplied or the step is reset or closed
  private var current: CloseableIterator[E] | Null = null
  // The step that supplied `current`. A copy made by `clone` starts with the original's `current` and `owner` (a
  // field-wise copy, then its `reset`), and must not close the original's live walk
  private var owner: AmoebaGraphStep[S, E] = this
  // Set when the traversal is profiled
  private var metrics: MutableMetrics | Null = null

  setIteratorSupplier(() => supply())

  /** The labels whose walks the iterator takes, or None for the ids or the full walk */
  private[amoebagraph_tinkerpop] def labelWalk: Option[Set[String]] = walkedLabels.map(_.toSet)

  /** `labelWalk`'s labels, in the container's order */
  private def walkedLabels: Option[Vector[String]] =
    if ids == null || ids.nonEmpty then
      None
    else
      hasContainers.asScala.iterator.filter(_.getKey == T.label.getAccessor).flatMap(AmoebaGraphStep.labels).nextOption()

  override def setMetrics(metrics: MutableMetrics): Unit = this.metrics = metrics

  // Also called from the Aspen client's context, when a label's lookup falls back: the consumer reads it afterwards
  private def annotate(text: String): Unit =
    val m = metrics
    if m != null then
      m.synchronized:
        m.setAnnotation("amoebagraph", text)

  private def supply(): java.util.Iterator[E] =
    closeCurrent()
    val graph = getTraversal.getGraph.get.asInstanceOf[AmoebaTinkerGraph]
    val vertices = classOf[Vertex].isAssignableFrom(returnClass)
    val elements: java.util.Iterator[? <: Element] =
      if ids == null then
        java.util.Collections.emptyIterator()
      else if ids.nonEmpty then
        if vertices then graph.vertices(ids*) else graph.edges(ids*)
      else
        walkedLabels match
          case Some(labels) =>
            planned(graph, Some(labels), vertices).getOrElse:
              annotate(labels.map(l => s"$l: label walk").mkString("; "))
              if vertices then graph.verticesWithLabels(labels.toSet) else graph.edgesWithLabels(labels.toSet)
          case None =>
            planned(graph, None, vertices).getOrElse:
              annotate("full walk")
              if vertices then graph.vertices() else graph.edges()
    val filtered = new AmoebaGraphStep.Filtered[E](elements.asInstanceOf[java.util.Iterator[E]],
      HasContainer.testAll(_, hasContainers))
    current = filtered
    filtered

  /** The labels' elements from their indexes, where some probed key has a Ready index of the step's element kind on
    * one of them; else None. With no `labels` (the step names none), they are those of the graph's elements that
    * every container on `T.label` admits, listed only once some probed key has a Ready index on some label. Reads
    * the index definitions only when the containers give probes
    */
  private def planned(graph: AmoebaTinkerGraph, named: Option[Vector[String]],
                      vertices: Boolean): Option[java.util.Iterator[? <: Element]] =
    val probes = IndexProbe.probes(hasContainers.asScala.toSeq)
    if probes.isEmpty then
      None
    else
      val element = if vertices then IndexedElement.Vertex else IndexedElement.Edge
      val ready = Blocking.await(graph.db.listIndexes())
        .filter(i => i.element == element && i.state == IndexState.Ready)
      val keys = probes.map(_.key).toSet
      if !ready.exists(i => named.forall(_.contains(i.label)) && keys.contains(i.key)) then
        None
      else
        val labels = named.getOrElse:
          val admitting = hasContainers.asScala.filter(_.getKey == T.label.getAccessor).toVector
          graph.labels(element).filter(label => admitting.forall(_.getPredicate.asInstanceOf[P[Any]].test(label)))
        val (elements, text) = graph.planned[Element](element, labels, probes, ready, annotate)
        annotate(text)
        Some(elements)

  private def closeCurrent(): Unit =
    val c = current
    current = null
    if c != null && (owner eq this) then
      c.close()

  /** A copy with its own containers, its own supplier and no iterator. `AbstractStep.clone` copies the fields and
    * resets the copy, whose `closeCurrent` then sees the original's iterator under the original's `owner` and leaves it
    * alone; the copy's supplier, copied bound to the original, is rebound to the copy
    */
  override def clone(): AmoebaGraphStep[S, E] =
    val copy = super.clone().asInstanceOf[AmoebaGraphStep[S, E]]
    copy.current = null
    copy.owner = copy
    copy.hasContainers = new java.util.ArrayList[HasContainer](hasContainers)
    copy.setIteratorSupplier(() => copy.supply())
    copy

  override def getHasContainers: java.util.List[HasContainer] = java.util.Collections.unmodifiableList(hasContainers)

  /** An `and` is split into its parts, so each part on `T.label` can choose a walk */
  override def addHasContainer(hasContainer: HasContainer): Unit =
    hasContainer.getPredicate match
      case and: AndP[?] =>
        and.getPredicates.asScala.foreach(p => addHasContainer(new HasContainer(hasContainer.getKey, p)))
      case _ =>
        hasContainers.add(hasContainer)

  override def reset(): Unit =
    super.reset()
    closeCurrent()

  override def close(): Unit =
    super.close()
    closeCurrent()

  override def toString: String =
    if hasContainers.isEmpty then
      super.toString
    else if ids == null || ids.isEmpty then
      StringFactory.stepString(this, returnClass.getSimpleName.toLowerCase, hasContainers)
    else
      StringFactory.stepString(this, returnClass.getSimpleName.toLowerCase, java.util.Arrays.toString(ids),
        hasContainers)

  override def hashCode(): Int = super.hashCode() ^ hasContainers.hashCode()

object AmoebaGraphStep:

  /** The labels a container on `T.label` admits, if it is an `eq` of a label or a `within` of labels */
  private def labels(c: HasContainer): Option[Vector[String]] =
    val p = c.getPredicate
    (p.getBiPredicate, p.getValue) match
      case (Compare.eq, label: String) => Some(Vector(label))
      case (Contains.within, labels: java.util.Collection[?]) if labels.asScala.forall(_.isInstanceOf[String]) =>
        Some(labels.asScala.map(_.asInstanceOf[String]).toVector.distinct)
      case _ => None

  /** The elements of `underlying` that pass `test`, closing `underlying` when closed */
  private final class Filtered[E](underlying: java.util.Iterator[E], test: E => Boolean) extends CloseableIterator[E]:
    private var lookahead: Option[E] = None

    override def hasNext: Boolean =
      while lookahead.isEmpty && underlying.hasNext do
        val e = underlying.next()
        if test(e) then
          lookahead = Some(e)
      lookahead.nonEmpty

    override def next(): E =
      if !hasNext then
        throw new NoSuchElementException()
      val e = lookahead.get
      lookahead = None
      e

    override def close(): Unit = CloseableIterator.closeIterator(underlying)
