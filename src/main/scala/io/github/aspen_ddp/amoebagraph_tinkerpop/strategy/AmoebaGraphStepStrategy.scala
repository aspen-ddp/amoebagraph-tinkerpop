package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import org.apache.tinkerpop.gremlin.process.traversal.{Step, Traversal, TraversalStrategy}
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep
import org.apache.tinkerpop.gremlin.process.traversal.step.map.{GraphStep, GraphStepContract, NoOpBarrierStep}
import org.apache.tinkerpop.gremlin.process.traversal.strategy.AbstractTraversalStrategy
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalHelper
import org.apache.tinkerpop.gremlin.structure.Element

import scala.jdk.CollectionConverters.*

/** Replaces each graph step with an `AmoebaGraphStep`, folding into it the `has` steps that follow (passing over
  * no-op barriers), so `g.V().hasLabel(x)` walks AmoebaGraph's label tree of `x` and not every vertex. Modelled on
  * TinkerGraph's `TinkerGraphStepStrategy`. Not applied on a `GraphComputer`, which the provider does not support
  */
final class AmoebaGraphStepStrategy private
  extends AbstractTraversalStrategy[TraversalStrategy.ProviderOptimizationStrategy]
  with TraversalStrategy.ProviderOptimizationStrategy:

  override def apply(traversal: Traversal.Admin[?, ?]): Unit =
    if !TraversalHelper.onGraphComputer(traversal) then
      for original <- TraversalHelper.getStepsOfClass(classOf[GraphStepContract[?, ?]], traversal).asScala do
        val step = new AmoebaGraphStep(original.asInstanceOf[GraphStepContract[Any, Element]])
        TraversalHelper.replaceStep(original.asInstanceOf[Step[Any, Any]], step.asInstanceOf[Step[Any, Any]],
          traversal.asInstanceOf[Traversal.Admin[Any, Any]])
        var current: Step[?, ?] = step.getNextStep
        while current.isInstanceOf[HasStep[?]] || current.isInstanceOf[NoOpBarrierStep[?]] do
          current match
            case has: HasStep[?] =>
              for c <- has.getHasContainers.asScala do
                if !GraphStep.processHasContainerIds(step, c) then
                  step.addHasContainer(c)
              TraversalHelper.copyLabels(has, has.getPreviousStep, false)
              traversal.removeStep(has)
            case _ => ()
          current = current.getNextStep

object AmoebaGraphStepStrategy:
  private val Instance = new AmoebaGraphStepStrategy

  def instance(): AmoebaGraphStepStrategy = Instance
