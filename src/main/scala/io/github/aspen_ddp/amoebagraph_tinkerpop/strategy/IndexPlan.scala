package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import io.github.aspen_ddp.amoebagraph.{IndexState, IndexedElement, PropertyIndex}

import java.util.concurrent.atomic.AtomicLong

/** Which property index answers a graph step's conditions on one label (docs/Design.md, "Property indexes") */
object IndexPlan:

  /** The probe to answer `label` from, with its index, or None to walk the label: the best-ranked probe (kind,
    * then fewest parts, then order) whose key has a Ready index of `element` on `label`; a unique index's
    * Equality probe ranks first
    */
  def choose(probes: Vector[Probe], ready: Vector[PropertyIndex], element: IndexedElement,
             label: String): Option[(Probe, PropertyIndex)] =
    val usable = probes.zipWithIndex.flatMap: (probe, order) =>
      ready.find(i => i.element == element && i.label == label && i.key == probe.key && i.state == IndexState.Ready)
        .map(index => (probe, index, order))
    usable.minByOption((probe, index, order) => (rank(probe, index), probe.parts.size, order))
      .map((probe, index, _) => (probe, index))

  private def rank(probe: Probe, index: PropertyIndex): Int =
    probe.kind match
      case ProbeKind.Equality if index.unique => 0
      case ProbeKind.Equality                 => 1
      case ProbeKind.BoundedRange             => 2
      case ProbeKind.OpenRange                => 3

  /** The kind as the profile names it */
  def kindName(kind: ProbeKind): String =
    kind match
      case ProbeKind.Equality     => "eq"
      case ProbeKind.BoundedRange => "range"
      case ProbeKind.OpenRange    => "open-range"

  /** Lookups started, for tests and the indexed conformance run */
  private[amoebagraph_tinkerpop] val lookups: AtomicLong = new AtomicLong()
