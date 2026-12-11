package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import org.apache.tinkerpop.gremlin.process.traversal.{P, Traversal}
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.process.traversal.step.filter.HasStep
import org.apache.tinkerpop.gremlin.structure.T
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import scala.jdk.CollectionConverters.*

/** `AmoebaGraphStepStrategy`: a leading `hasLabel` walks AmoebaGraph's label trees, with the same results as without
  * the strategy
  */
class LabelWalkSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with TimeLimitedTests:

  // No test may hang: each is interrupted after this
  val timeLimit: Span = Span(120, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  /** 20 vertices labelled `a` and 20 `b`, each with `n` its index; an `x` edge from each `a` to its `b`, and a `y`
    * edge from each of the first 5
    */
  private lazy val graph: AmoebaTinkerGraph =
    val graph = AmoebaTinkerGraph.open(aspen.newDatabase())
    for i <- 0 until 20 do
      val a = graph.addVertex(T.id, s"a$i", T.label, "a", "n", Integer.valueOf(i))
      val b = graph.addVertex(T.id, s"b$i", T.label, "b", "n", Integer.valueOf(i))
      a.addEdge("x", b, T.id, s"x$i")
      if i < 5 then
        b.addEdge("y", a, T.id, s"y$i")
    graph.tx().commit()
    graph

  private def g: GraphTraversalSource = graph.traversal()

  private def without: GraphTraversalSource = g.withoutStrategies(classOf[AmoebaGraphStepStrategy])

  /** The traversal's steps once its strategies are applied */
  private def applied(t: Traversal[?, ?]): Traversal.Admin[?, ?] =
    val admin = t.asAdmin()
    admin.applyStrategies()
    admin

  /** The graph step a traversal starts with once its strategies are applied, which folds its `has` steps */
  private def graphStep(t: Traversal[?, ?]): AmoebaGraphStep[?, ?] =
    val admin = applied(t)
    admin.getSteps.asScala.collect { case s: HasStep[?] => s } shouldBe empty
    admin.getStartStep match
      case s: AmoebaGraphStep[?, ?] => s
      case other => fail(s"Not an AmoebaGraphStep: $other")

  private def ids(t: Traversal[?, ? <: org.apache.tinkerpop.gremlin.structure.Element]): Set[AnyRef] =
    t.toList.asScala.map(_.id()).toSet

  test("hasLabel uses the label walk"):
    g.V().hasLabel("a").explain().toString should include("AmoebaGraphStep(vertex,[~label.eq(a)])")
    graphStep(g.V().hasLabel("a")).labelWalk shouldBe Some(Set("a"))
    applied(without.V().hasLabel("a")).getStartStep should not be an[AmoebaGraphStep[?, ?]]
    val found = ids(g.V().hasLabel("a"))
    found shouldBe ids(without.V().hasLabel("a"))
    found shouldBe (0 until 20).map(i => s"a$i").toSet

  test("hasLabel within two labels"):
    graphStep(g.V().hasLabel("a", "b")).labelWalk shouldBe Some(Set("a", "b"))
    graphStep(g.V().has(T.label, P.within("a", "c"))).labelWalk shouldBe Some(Set("a", "c"))
    val found = ids(g.V().hasLabel("a", "b"))
    found shouldBe ids(without.V().hasLabel("a", "b"))
    found.size shouldBe 40
    ids(g.V().has(T.label, P.within("a", "c"))) shouldBe (0 until 20).map(i => s"a$i").toSet
    // Two label containers: the walk of the first, filtered by both
    ids(g.V().hasLabel("a").hasLabel("b")) shouldBe empty

  test("has without label still filters"):
    graphStep(g.V().has("n", 3)).labelWalk shouldBe None
    ids(g.V().has("n", 3)) shouldBe Set("a3", "b3")
    ids(g.V().has("n", 3)) shouldBe ids(without.V().has("n", 3))
    // Not eq or within: the full walk
    graphStep(g.V().has(T.label, P.neq("a"))).labelWalk shouldBe None
    ids(g.V().has(T.label, P.neq("a"))) shouldBe (0 until 20).map(i => s"b$i").toSet
    // A label walk whose other containers still filter
    val step = graphStep(g.V().hasLabel("a").has("n", P.lt(5)))
    step.labelWalk shouldBe Some(Set("a"))
    step.getHasContainers.size shouldBe 2
    ids(g.V().hasLabel("a").has("n", P.lt(5))) shouldBe (0 until 5).map(i => s"a$i").toSet
    // Ids given: those, filtered
    ids(g.V("a1", "b1", "a2").hasLabel("a")) shouldBe Set("a1", "a2")
    graphStep(g.V("a1").hasLabel("a")).labelWalk shouldBe None

  test("edges by label"):
    graphStep(g.E().hasLabel("y")).labelWalk shouldBe Some(Set("y"))
    val found = ids(g.E().hasLabel("y"))
    found shouldBe ids(without.E().hasLabel("y"))
    found shouldBe (0 until 5).map(i => s"y$i").toSet
    ids(g.E().hasLabel("x", "y")).size shouldBe 25
    ids(g.E().hasLabel("x").has(T.id, P.within("x1", "y1", "x2"))) shouldBe Set("x1", "x2")

  test("label walks in an open transaction see its uncommitted adds and removes"):
    /** Each label walk as the same traversal without the strategy, which walks every element */
    def same(expected: Map[String, Boolean]): Unit =
      for label <- List("a", "b") do
        withClue(s"V $label: "):
          ids(g.V().hasLabel(label)) shouldBe ids(without.V().hasLabel(label))
      for label <- List("x", "y", "z") do
        withClue(s"E $label: "):
          ids(g.E().hasLabel(label)) shouldBe ids(without.E().hasLabel(label))
      val seen = ids(g.V().hasLabel("a")) ++ ids(g.E().hasLabel("x", "y", "z"))
      for (id, present) <- expected do
        withClue(s"$id: "):
          seen.contains(id) shouldBe present
    try
      val added = graph.addVertex(T.id, "a-new", T.label, "a")
      val b0 = graph.vertices("b0").next()
      added.addEdge("z", b0, T.id, "z-new")
      b0.addEdge("y", added, T.id, "y-new")
      same(Map("a-new" -> true, "z-new" -> true, "y-new" -> true))
      // A vertex removed takes its edges (x1 and y1); an edge removed alone
      graph.vertices("a1").next().remove()
      graph.edges("y2").next().remove()
      graph.edges("x3").next().remove()
      same(Map("a1" -> false, "x1" -> false, "y1" -> false, "y2" -> false, "x3" -> false, "a2" -> true,
        "x2" -> true, "a-new" -> true))
      // Removed after being added in the same transaction
      added.remove()
      same(Map("a-new" -> false, "z-new" -> false, "y-new" -> false))
    finally graph.tx().rollback()
    // Rolled back: the committed graph again
    ids(g.V().hasLabel("a")) shouldBe (0 until 20).map(i => s"a$i").toSet
    ids(g.E().hasLabel("y")) shouldBe (0 until 5).map(i => s"y$i").toSet

  test("a traversal cloned after it started owns its walk, the original keeps its own"):
    def check(make: () => Traversal[?, ? <: org.apache.tinkerpop.gremlin.structure.Element], expected: Set[AnyRef]) =
      val original = make()
      val first = original.next().id()
      val copy = original.asAdmin().clone()
      // Interleaved, so each step's supply and close run while the other's walk is live
      val fromOriginal = scala.collection.mutable.ArrayBuffer[AnyRef](first)
      val fromCopy = scala.collection.mutable.ArrayBuffer[AnyRef]()
      while original.hasNext || copy.hasNext do
        if copy.hasNext then
          fromCopy += copy.next().id()
        if original.hasNext then
          fromOriginal += original.next().id()
      fromOriginal.toList.sorted(using Ordering.by[AnyRef, String](_.toString)) shouldBe
        expected.toList.sorted(using Ordering.by[AnyRef, String](_.toString))
      fromCopy.toSet shouldBe expected
      fromCopy.size shouldBe expected.size
      // A clone of the clone, reset by its cloning, runs whole and leaves the others alone
      copy.asAdmin().clone().toList.size shouldBe expected.size
    check(() => g.V().hasLabel("a"), (0 until 20).map(i => s"a$i": AnyRef).toSet)
    check(() => g.E().hasLabel("x"), (0 until 20).map(i => s"x$i": AnyRef).toSet)

  test("limit over a label walk ends it"):
    // Settled: threads of earlier work that are ending have ended
    g.V().hasLabel("a").limit(1).toList
    Thread.sleep(500)
    val before = Thread.activeCount
    for _ <- 1 to 200 do
      g.V().hasLabel("a").limit(1).toList.size shouldBe 1
    Thread.sleep(500)
    Thread.activeCount should be <= before + 5
