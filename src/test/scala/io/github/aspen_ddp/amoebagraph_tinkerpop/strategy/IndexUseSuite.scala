package io.github.aspen_ddp.amoebagraph_tinkerpop.strategy

import com.google.protobuf.ByteString
import io.github.aspen_ddp.amoebagraph.{GraphDatabase, IndexState, IndexedElement, PropertyIndex}
import io.github.aspen_ddp.amoebagraph_tinkerpop.{AmoebaTinkerGraph, BlockingAspen}
import org.apache.tinkerpop.gremlin.process.traversal.{P, Traversal, TextP}
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource
import org.apache.tinkerpop.gremlin.process.traversal.util.TraversalMetrics
import org.apache.tinkerpop.gremlin.structure.{Element, T, Vertex}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.{ThreadSignaler, TimeLimitedTests}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Seconds, Span}

import java.math.{BigDecimal as JBigDecimal, BigInteger}
import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/** Graph steps answer `has()` from Ready property indexes, per label, with the same results as without the strategy */
class IndexUseSuite extends AnyFunSuite with Matchers with BeforeAndAfterAll with TimeLimitedTests:

  // No test may hang: each is interrupted after this
  val timeLimit: Span = Span(300, Seconds)
  override val defaultTestSignaler = ThreadSignaler

  private val aspen = BlockingAspen()

  override def afterAll(): Unit = aspen.shutdown()

  private def await[A](f: scala.concurrent.Future[A]): A = Await.result(f, 60.seconds)

  /** Nicknames of the first persons: ASCII, Latin-1, CJK, emoji (above U+FFFF, surrogates in UTF-16) and the private
    * use area from U+E000 (above the surrogates in UTF-16, below emoji in code points)
    */
  private val Nicks = Vector("alpha", "Zed", "mike", "ümlaut", "été", "日本",
    "日", "😀smile", "😀", "priv", "", "￯end", "a😀", "a",
    "aü", "m😀", "m", "z", "ÿ", "퟿hangul")

  /** The type of each group of 25 persons' `age`: every numeric type */
  private val AgeTypes: Vector[Int => Number] = Vector(
    i => java.lang.Byte.valueOf(i.toByte), i => java.lang.Short.valueOf(i.toShort), i => Integer.valueOf(i),
    i => java.lang.Long.valueOf(i.toLong), i => java.lang.Float.valueOf(i.toFloat),
    i => java.lang.Double.valueOf(i.toDouble), i => BigInteger.valueOf(i.toLong), i => JBigDecimal.valueOf(i.toLong))

  /** 200 `person`s `p<i>`: `name` (`marko` every 50th), `age` 20 to 44 in each numeric type, unique `email`, a `nick`
    * for the first 20; `p-half` of age 29.5; 10 `robot`s `r<i>` (`r0` named `marko`) with duplicate `model`s and a
    * `serial`; `knows` edges `k<i>` along the first 60 persons with `since` (Integer) and `weight` (Double)
    */
  private def populate(graph: AmoebaTinkerGraph): Unit =
    for i <- 0 until 200 do
      val name = if i % 50 == 0 then "marko" else s"n$i"
      val props = Seq[AnyRef](T.id, s"p$i", T.label, "person", "name", name, "age", AgeTypes(i / 25)(20 + i % 25),
        "email", s"p$i@example.org") ++ (if i < Nicks.size then Seq("nick", Nicks(i)) else Nil)
      graph.addVertex(props*)
    graph.addVertex(T.id, "p-half", T.label, "person", "name", "half", "age", java.lang.Double.valueOf(29.5))
    for i <- 0 until 10 do
      val name = if i == 0 then "marko" else s"r$i"
      graph.addVertex(T.id, s"r$i", T.label, "robot", "name", name, "model", if i < 5 then "m1" else "m2",
        "serial", Integer.valueOf(i))
    for i <- 0 until 60 do
      val out = graph.vertices(s"p$i").next()
      val in = graph.vertices(s"p${i + 1}").next()
      out.addEdge("knows", in, T.id, s"k$i", "since", Integer.valueOf(2000 + i % 20),
        "weight", java.lang.Double.valueOf(i / 10.0))
    graph.tx().commit()

  private def declare(db: GraphDatabase, label: String, key: String, unique: Boolean = false,
                      element: IndexedElement = IndexedElement.Vertex): Unit =
    await(db.declareIndex(label, key, unique, element))

  /** Blocks until the vertex index on (label, key) is `Failed` */
  private def awaitFailed(db: GraphDatabase, label: String, key: String): Unit =
    val deadline = System.nanoTime() + 120.seconds.toNanos
    while !await(db.listIndexes()).exists(i => i.label == label && i.key == key &&
        i.element == IndexedElement.Vertex && i.state.isInstanceOf[IndexState.Failed]) do
      if System.nanoTime() > deadline then
        fail(s"the index on $label.$key has not failed")
      Thread.sleep(50)

  private lazy val graph: AmoebaTinkerGraph =
    val db = aspen.newDatabase()
    val graph = AmoebaTinkerGraph.open(db)
    populate(graph)
    declare(db, "person", "name")
    declare(db, "person", "age")
    declare(db, "person", "nick")
    declare(db, "knows", "since", element = IndexedElement.Edge)
    declare(db, "person", "email", unique = true)
    aspen.awaitIndex(db, "person", "name")
    aspen.awaitIndex(db, "person", "age")
    aspen.awaitIndex(db, "person", "nick")
    aspen.awaitIndex(db, "knows", "since", IndexedElement.Edge)
    aspen.awaitIndex(db, "person", "email")
    graph

  private def g: GraphTraversalSource = graph.traversal()

  private def without(g: GraphTraversalSource): GraphTraversalSource =
    g.withoutStrategies(classOf[AmoebaGraphStepStrategy])

  /** The ids a traversal yields, as a multiset */
  private def ids(t: Traversal[?, ? <: Element]): Map[AnyRef, Int] =
    t.toList.asScala.toList.groupBy(_.id()).view.mapValues(_.size).toMap

  /** The traversal yields what it yields without the strategy, and something */
  private def same(make: GraphTraversalSource => Traversal[?, ? <: Element], source: GraphTraversalSource = g,
                   nonEmpty: Boolean = true, indexed: Boolean = false): Map[AnyRef, Int] =
    if indexed then
      answeredByIndex(make(source))
    val found = ids(make(source))
    found shouldBe ids(make(without(source)))
    if nonEmpty then
      found should not be empty
    found

  /** The `amoebagraph` annotation of the profiled traversal's graph step */
  private def annotation(t: Traversal[?, ?]): AnyRef =
    val metrics = t.profile().next().asInstanceOf[TraversalMetrics]
    val step = metrics.getMetrics.asScala.find(_.getName.startsWith("AmoebaGraphStep")).getOrElse(
      fail(s"No graph step in $metrics"))
    step.getAnnotation("amoebagraph")

  /** Runs the profiled traversal: every label of its plan was answered by an index, none fell back to its walk, and
    * the lookups started are the plan's parts
    */
  private def answeredByIndex(t: Traversal[?, ?]): Unit =
    val before = IndexPlan.lookups.get
    val text = annotation(t).toString
    text should not include "label walk"
    text should not include "fell back"
    text should not include "full walk"
    text should include("index ")
    val parts = "(\\d+) parts".r.findAllMatchIn(text).map(_.group(1).toInt).sum
    IndexPlan.lookups.get - before shouldBe parts

  test("equality and within lookups answer from the index"):
    val before = IndexPlan.lookups.get
    same(_.V().has("person", "name", "marko"), indexed = true).keySet shouldBe Set("p0", "p50", "p100", "p150")
    same(_.V().has("person", "age", P.within(Integer.valueOf(29), java.lang.Long.valueOf(30L))), indexed = true).size shouldBe 16
    same(_.V().has("person", "email", "p7@example.org"), indexed = true).keySet shouldBe Set("p7")
    IndexPlan.lookups.get should be > before

  test("numeric lookups match every numeric type"):
    val nines: Vector[Number] = Vector(java.lang.Byte.valueOf(29.toByte), java.lang.Short.valueOf(29.toShort),
      Integer.valueOf(29), java.lang.Long.valueOf(29L), java.lang.Float.valueOf(29f), java.lang.Double.valueOf(29d),
      BigInteger.valueOf(29), JBigDecimal.valueOf(29), new JBigDecimal("29.000"))
    for x <- nines do
      withClue(s"${x.getClass.getSimpleName} $x: "):
        same(_.V().has("person", "age", x), indexed = true).size shouldBe 8
    val between = same(_.V().has("person", "age", P.between(java.lang.Double.valueOf(28.5d),
      java.lang.Long.valueOf(30L))), indexed = true)
    between.size shouldBe 9
    between.keySet should contain("p-half")
    same(_.V().has("person", "age", P.gt(java.lang.Float.valueOf(43.5f))), indexed = true).size shouldBe 8
    same(_.V().has("person", "age", P.lte(BigInteger.valueOf(20))), indexed = true).size shouldBe 8

  test("string ranges follow compareTo"):
    val bounds = Vector("m", "a", "ü", "日", "😀", "", "￯", "m", "a\ud83d",
      "퟿")
    // A lone surrogate has no UTF-8 encoding: no probe, the label is walked
    def indexable(b: String): Boolean = !b.codePoints.toArray.exists(c => c >= 0xD800 && c <= 0xDFFF)
    for b <- bounds do
      withClue(s"bound ${b.codePoints.toArray.map(Integer.toHexString).mkString(" ")}: "):
        same(_.V().has("person", "nick", P.gt(b)), nonEmpty = false, indexed = indexable(b))
        same(_.V().has("person", "nick", P.lt(b)), nonEmpty = false, indexed = indexable(b))
        same(_.V().has("person", "nick", TextP.startingWith(b)), nonEmpty = false, indexed = indexable(b))
        for b2 <- bounds do
          same(_.V().has("person", "nick", P.between(b, b2)), nonEmpty = false,
            indexed = indexable(b) && indexable(b2))
    same(_.V().has("person", "nick", P.gt("😀")), indexed = true).keySet shouldBe Set("p7", "p9", "p10", "p11")

  test("edge lookups answer from edge indexes"):
    val before = IndexPlan.lookups.get
    same(_.E().has("knows", "since", P.gte(Integer.valueOf(2010))), indexed = true).size shouldBe 30
    same(_.E().has("knows", "since", java.lang.Long.valueOf(2005L)), indexed = true).keySet shouldBe Set("k5", "k25", "k45")
    IndexPlan.lookups.get should be > before

  test("a label without the index is walked, one with it looked up"):
    same(_.V().hasLabel("person", "robot").has("name", "marko")).keySet shouldBe
      Set("p0", "p50", "p100", "p150", "r0")
    same(_.V().hasLabel("person", "robot").has("name", "r3")).keySet shouldBe Set("r3")
    annotation(g.V().hasLabel("person", "robot").has("name", "marko")) shouldBe
      "person: index name (eq, 1 parts); robot: label walk"

  test("Failed and absent indexes are walked"):
    val db = graph.db
    declare(db, "robot", "model", unique = true)
    awaitFailed(db, "robot", "model")
    declare(db, "robot", "serial")
    aspen.awaitIndex(db, "robot", "serial")
    await(db.dropIndex("robot", "serial"))
    val before = IndexPlan.lookups.get
    same(_.V().has("robot", "model", "m1")).size shouldBe 5
    same(_.V().has("robot", "serial", P.lt(Integer.valueOf(3)))).size shouldBe 3
    same(_.V().has("robot", "name", "marko")).keySet shouldBe Set("r0")
    same(_.V().has("person", "email2", "x"), nonEmpty = false)
    same(_.E().has("knows", "weight", P.gt(java.lang.Double.valueOf(5.0)))).size shouldBe 9
    IndexPlan.lookups.get shouldBe before

  test("choose takes only Ready indexes, best kind first"):
    def index(key: String, state: IndexState, unique: Boolean = false, label: String = "person",
              element: IndexedElement = IndexedElement.Vertex) =
      PropertyIndex(element, label, key, unique, state, None)
    val part = ProbePart.Exact(ByteString.copyFromUtf8("x"))
    val range = ProbePart.Range(None, None)
    val eqA = Probe("a", ProbeKind.Equality, Vector(part, part))
    val eqB = Probe("b", ProbeKind.Equality, Vector(part))
    val rangeC = Probe("c", ProbeKind.BoundedRange, Vector(range))
    val openD = Probe("d", ProbeKind.OpenRange, Vector(range))
    val all = Vector(openD, rangeC, eqA, eqB)
    val v = IndexedElement.Vertex
    // Only Ready indexes, of the element kind and label
    IndexPlan.choose(all, Vector(index("b", IndexState.Building), index("a", IndexState.Failed("dup"))), v,
      "person") shouldBe None
    IndexPlan.choose(all, Vector(index("b", IndexState.Ready, element = IndexedElement.Edge)), v, "person") shouldBe
      None
    IndexPlan.choose(all, Vector(index("b", IndexState.Ready, label = "robot")), v, "person") shouldBe None
    // Kind first, then fewest parts, then order
    val ready = Vector("a", "b", "c", "d").map(index(_, IndexState.Ready))
    IndexPlan.choose(all, ready, v, "person").map(_._1) shouldBe Some(eqB)
    IndexPlan.choose(Vector(openD, rangeC), ready, v, "person").map(_._1) shouldBe Some(rangeC)
    IndexPlan.choose(Vector(openD), ready, v, "person") shouldBe Some((openD, ready(3)))
    val eqB2 = Probe("b2", ProbeKind.Equality, Vector(part))
    IndexPlan.choose(Vector(eqB2, eqB), ready :+ index("b2", IndexState.Ready), v, "person").map(_._1) shouldBe
      Some(eqB2)
    // A unique index's equality probe first, even with more parts
    val withUnique = Vector(index("a", IndexState.Ready, unique = true), index("b", IndexState.Ready))
    IndexPlan.choose(all, withUnique, v, "person") shouldBe Some((eqA, withUnique(0)))
    // A unique index's range ranks as any range
    val uniqueC = Vector(index("c", IndexState.Ready, unique = true), index("b", IndexState.Ready))
    IndexPlan.choose(all, uniqueC, v, "person").map(_._1) shouldBe Some(eqB)
    // No parts: valid, and cheapest
    val none = Probe("a", ProbeKind.Equality, Vector.empty)
    IndexPlan.choose(Vector(eqB, none), ready, v, "person").map(_._1) shouldBe Some(none)

  test("in a transaction, lookups see its own writes"):
    def check(): Unit =
      same(_.V().has("person", "name", "marko"))
      same(_.V().has("person", "age", Integer.valueOf(29)))
      same(_.V().has("person", "age", P.between(Integer.valueOf(28), Integer.valueOf(31))))
      same(_.V().hasLabel("person", "robot").has("name", "marko"))
      same(_.V().has("person", "email", P.within("p1@example.org", "new@example.org")), nonEmpty = false)
      same(_.E().has("knows", "since", P.gte(Integer.valueOf(2010))))
      same(_.E().has("knows", "since", Integer.valueOf(2015)))
    try
      val added = graph.addVertex(T.id, "t-new", T.label, "person", "name", "marko", "age", Integer.valueOf(29),
        "email", "new@example.org")
      graph.vertices("p28").next().remove()
      graph.vertices("p53").next().property("age", java.lang.Long.valueOf(31L))
      graph.vertices("p30").next().property("name", "marko")
      graph.vertices("p50").next().property("name", "not marko")
      graph.vertices("p1").next().property("email", "p1-moved@example.org")
      graph.vertices("p2").next().addEdge("knows", added, T.id, "k-new", "since", Integer.valueOf(2015))
      graph.edges("k15").next().remove()
      graph.edges("k3").next().property("since", Integer.valueOf(2015))
      graph.edges("k35").next().property("since", Integer.valueOf(1999))
      check()
      val marko = ids(g.V().has("person", "name", "marko")).keySet
      marko shouldBe Set("p0", "p30", "p100", "p150", "t-new")
      ids(g.E().has("knows", "since", Integer.valueOf(2015))).keySet shouldBe Set("k3", "k55", "k-new")
      // Added then removed in the same transaction
      added.remove()
      check()
      ids(g.V().has("person", "name", "marko")).keySet should not contain "t-new"
    finally graph.tx().rollback()
    ids(g.V().has("person", "name", "marko")).keySet shouldBe Set("p0", "p50", "p100", "p150")

  test("limit ends the lookup"):
    g.V().has("person", "age", P.gt(Integer.valueOf(0))).limit(1).toList
    Thread.sleep(500)
    val before = Thread.activeCount
    val lookups = IndexPlan.lookups.get
    for _ <- 1 to 200 do
      g.V().has("person", "age", P.gt(Integer.valueOf(0))).limit(1).toList.size shouldBe 1
    // Settles: each lookup ended, once a bounded one has read the rest of its range (AmoebaGraph reads it, skipping
    // entries, after its fn fails), so no read is left (Aspen's test reads each hold a thread while pending)
    val deadline = System.nanoTime + 30.seconds.toNanos
    while Thread.activeCount > before + 5 && System.nanoTime < deadline do
      Thread.sleep(100)
    Thread.activeCount should be <= before + 5
    IndexPlan.lookups.get should be > lookups

  test("an index dropped before a lookup yields falls back; mid-lookup fails naming it"):
    val db = aspen.newDatabase()
    val dropping = AmoebaTinkerGraph.open(db)
    populate(dropping)
    declare(db, "person", "age")
    declare(db, "person", "name")
    aspen.awaitIndex(db, "person", "age")
    aspen.awaitIndex(db, "person", "name")
    val dg = dropping.traversal()
    // Dropped between supply and the first hasNext: the label's walk
    val probes = Vector(Probe("name", ProbeKind.Equality, Vector(ProbePart.Exact(
      io.github.aspen_ddp.amoebagraph_tinkerpop.codec.ValueCodec.encode("marko")))))
    val ready = await(db.listIndexes())
    val (planned, text) = dropping.planned[Vertex](IndexedElement.Vertex, Vector("person"), probes, ready)
    text shouldBe "person: index name (eq, 1 parts)"
    await(db.dropIndex("person", "name"))
    val walked = planned.asScala.map(_.id()).toList
    walked.size shouldBe 201
    walked.distinct.size shouldBe 201
    same(_.V().has("person", "name", "marko"), dg)
    dropping.tx().rollback()
    // The plan run is reported: the label's lookup fell back to its walk
    declare(db, "person", "name")
    aspen.awaitIndex(db, "person", "name")
    val fellBack = new java.util.concurrent.atomic.AtomicReference[String]("")
    val ready2 = await(db.listIndexes())
    val (planned2, text2) = dropping.planned[Vertex](IndexedElement.Vertex, Vector("person", "robot"), probes, ready2,
      fellBack.set)
    text2 shouldBe "person: index name (eq, 1 parts); robot: label walk"
    await(db.dropIndex("person", "name"))
    planned2.asScala.size shouldBe 211
    fellBack.get shouldBe "person: index name (eq, 1 parts), fell back to label walk; robot: label walk"
    dropping.tx().rollback()
    // Dropped after the first element of a 200-element lookup: fails, naming the index
    val t = dg.V().has("person", "age", P.gt(Integer.valueOf(0)))
    t.hasNext shouldBe true
    t.next()
    await(db.dropIndex("person", "age"))
    val e = the[IllegalStateException] thrownBy t.toList
    e.getMessage should include("person.age")
    dropping.tx().rollback()

  test("a step naming no label looks up indexed labels and walks the rest"):
    val before = IndexPlan.lookups.get
    same(_.V().has("name", "marko")).keySet shouldBe Set("p0", "p50", "p100", "p150", "r0")
    IndexPlan.lookups.get - before shouldBe 1
    annotation(g.V().has("name", "marko")) shouldBe "person: index name (eq, 1 parts); robot: label walk"
    same(_.V().has("age", P.gt(Integer.valueOf(40))))
    same(_.V().has("name", P.within()), nonEmpty = false) shouldBe empty
    annotation(g.V().has("name", P.within())) shouldBe "person: index name (eq, 0 parts); robot: label walk"
    same(_.V().has("name", P.within("marko", "r3")))
    same(_.E().has("since", Integer.valueOf(2010))).keySet shouldBe Set("k10", "k30", "k50")
    annotation(g.E().has("since", Integer.valueOf(2010))) shouldBe "knows: index since (eq, 7 parts)"

  test("no index on the key: the full walk, no listing"):
    val before = IndexPlan.lookups.get
    same(_.V().has("model", "m1")).size shouldBe 5
    same(_.V().has("weight", P.gt(java.lang.Double.valueOf(5.0))).has("nothing", "x"), nonEmpty = false)
    same(_.E().has("weight", P.gt(java.lang.Double.valueOf(5.0)))).size shouldBe 9
    // An edge index does not serve a vertex step
    same(_.V().has("since", Integer.valueOf(2010)), nonEmpty = false)
    annotation(g.V().has("model", "m1")) shouldBe "full walk"
    annotation(g.V().has("since", Integer.valueOf(2010))) shouldBe "full walk"
    annotation(g.V()) shouldBe "full walk"
    IndexPlan.lookups.get shouldBe before

  test("a label predicate other than eq or within filters the listed labels"):
    val before = IndexPlan.lookups.get
    same(_.V().has(T.label, P.neq("robot")).has("name", "marko")).keySet shouldBe Set("p0", "p50", "p100", "p150")
    IndexPlan.lookups.get - before shouldBe 1
    annotation(g.V().has(T.label, P.neq("robot")).has("name", "marko")) shouldBe "person: index name (eq, 1 parts)"
    same(_.V().has(T.label, P.without("person")).has("name", "marko")).keySet shouldBe Set("r0")
    same(_.V().has(T.label, TextP.startingWith("per")).has("name", "marko"))
    same(_.V().has(T.label, P.neq("robot").and(P.neq("person"))).has("name", "marko"), nonEmpty = false)

  test("a vertex of a new label added in the transaction is found"):
    try
      graph.addVertex(T.id, "g1", T.label, "gadget", "name", "marko")
      graph.vertices("p1").next().property("name", "marko")
      same(_.V().has("name", "marko")).keySet shouldBe Set("p0", "p1", "p50", "p100", "p150", "r0", "g1")
      annotation(g.V().has("name", "marko")) shouldBe
        "gadget: label walk; person: index name (eq, 1 parts); robot: label walk"
      graph.vertices("p1").next().addEdge("friend", graph.vertices("p2").next(), T.id, "f1", "since", Integer.valueOf(2010))
      same(_.E().has("since", Integer.valueOf(2010))).keySet should contain("f1")
    finally graph.tx().rollback()
    ids(g.V().has("name", "marko")).keySet shouldBe Set("p0", "p50", "p100", "p150", "r0")

  test("profile reports the plan"):
    annotation(g.V().has("person", "name", "marko")) shouldBe "person: index name (eq, 1 parts)"
    annotation(g.V().has("person", "age", P.gt(Integer.valueOf(40)))) shouldBe "person: index age (open-range, 8 parts)"
    annotation(g.V().has("person", "age", P.gt(Integer.valueOf(40))).has("name", "marko")) shouldBe
      "person: index name (eq, 1 parts)"
    annotation(g.E().has("knows", "since", P.between(Integer.valueOf(1), Integer.valueOf(2)))) shouldBe
      "knows: index since (range, 8 parts)"
    annotation(g.V().has("person", "name", P.within())) shouldBe "person: index name (eq, 0 parts)"


  /** 3 `person`s `n<i>` of status `new`, 2 `p<i>` of status `pending`, all with Byte ages, and a `robot` `r0` of status
    * `new`; indexes on person.status and person.age
    */
  private lazy val moving: AmoebaTinkerGraph =
    val db = aspen.newDatabase()
    val moving = AmoebaTinkerGraph.open(db)
    for i <- 0 until 3 do
      moving.addVertex(T.id, s"n$i", T.label, "person", "status", "new", "age", java.lang.Byte.valueOf((20 + i).toByte))
    for i <- 0 until 2 do
      moving.addVertex(T.id, s"p$i", T.label, "person", "status", "pending", "age",
        java.lang.Byte.valueOf((30 + i).toByte))
    moving.addVertex(T.id, "r0", T.label, "robot", "status", "new")
    moving.tx().commit()
    declare(db, "person", "status")
    declare(db, "person", "age")
    aspen.awaitIndex(db, "person", "status")
    aspen.awaitIndex(db, "person", "age")
    moving

  /** The writing traversal yields, in an open transaction, each element once, and what the scan yields */
  private def yieldsOnce(make: GraphTraversalSource => Traversal[?, AnyRef]): Unit =
    def run(source: GraphTraversalSource): List[AnyRef] =
      try make(source).toList.asScala.toList
      finally moving.tx().rollback()
    val indexed = run(moving.traversal())
    val scanned = run(without(moving.traversal()))
    indexed.distinct shouldBe indexed
    indexed.sortBy(_.toString) shouldBe scanned.sortBy(_.toString)

  test("a within() lookup yields an element moved into a later part once"):
    annotation(moving.traversal().V().has("person", "status", P.within("new", "pending"))) shouldBe
      "person: index status (eq, 2 parts)"
    yieldsOnce(_.V().has("person", "status", P.within("new", "pending")).property("status", "pending").id())
    // Unlabelled: the indexed label deduplicates, the walked one is unaffected
    yieldsOnce(_.V().has("status", P.within("new", "pending")).property("status", "pending").id())

  test("a numeric lookup yields an element moved into a later type's part once"):
    annotation(moving.traversal().V().has("person", "age", P.gte(Integer.valueOf(20)))) shouldBe
      "person: index age (open-range, 8 parts)"
    // Byte-stored ages move to the Integer part, probed after the Byte one
    yieldsOnce(_.V().has("person", "age", P.gte(Integer.valueOf(20))).property("age", Integer.valueOf(100)).id())

  test("unreadable index definitions plan walks"):
    val g = moving.traversal()
    moving.planningIndexes = () => scala.concurrent.Future.failed(new RuntimeException("no generation"))
    try
      val before = IndexPlan.lookups.get
      same(_.V().has("person", "status", "new"), g).keySet shouldBe Set("n0", "n1", "n2")
      same(_.V().has("status", "new"), g).keySet shouldBe Set("n0", "n1", "n2", "r0")
      same(_.V().hasLabel("person", "robot").has("status", "new"), g).size shouldBe 4
      IndexPlan.lookups.get shouldBe before
      annotation(g.V().has("person", "status", "new")) shouldBe "index definitions unreadable; person: label walk"
      annotation(g.V().hasLabel("person", "robot").has("status", "new")) shouldBe
        "index definitions unreadable; person: label walk; robot: label walk"
      annotation(g.V().has("status", "new")) shouldBe "index definitions unreadable; full walk"
    finally moving.planningIndexes = () => moving.db.listIndexes()
    annotation(g.V().has("person", "status", "new")) shouldBe "person: index status (eq, 1 parts)"
