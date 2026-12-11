# Using AmoebaGraph's Property Indexes: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `g.V()` / `g.E()` steps answer their folded `has()` conditions from AmoebaGraph's `Ready` property indexes,
with results identical to a scan, and indexes are managed through `g.call()` services.

**Architecture:** A pure translator turns a step's `HasContainer`s into probes (exact byte values and byte ranges that
are a superset of what the containers accept). At run time `AmoebaGraphStep` reads the index definitions, plans each
label (an index's lookups or the label's walk), and runs the plan as one lazy `WalkIterator`; the containers still
filter everything. AmoebaGraph first gains a label listing, for steps naming no label.

**Tech Stack:** Scala 3, sbt, Apache TinkerPop 3.8.2 (gremlin-core, gremlin-server, gremlin-driver, gremlin-test with
Cucumber), AmoebaGraph and Aspen (published locally), ScalaTest 3.2.

**Spec:** `docs/superpowers/specs/2026-12-11-property-index-use-design.md`. Read it, and this repository's `CLAUDE.md`,
before any task. Task 1 is in `../amoebagraph`: read its `CLAUDE.md` first.

## Global Constraints

- No result of any traversal may depend on whether an index exists, is building, or was used.
- `Building` and `Failed` indexes are never used for lookups.
- No I/O while a strategy is applied; the plan is made when the step supplies its iterator.
- Every folded `HasContainer` keeps filtering the step's output, whatever the plan.
- This project uses only AmoebaGraph's public API: nothing under `io.github.aspen_ddp.amoebagraph.impl`, no code in an
  `io.github.aspen_ddp.amoebagraph` or `io.github.aspen_ddp.aspen` package (`BoundarySuite`).
- Never block on the Aspen client's context (`client.clientContext`); walks are push walks through `impl.WalkIterator`.
- Scala 3 quiet syntax, indented `if`/`then`/`else`; no single-line `if a then b` unless clearer.
- After any change in `../amoebagraph`: `sbt publishLocal` there before building this repository.
- Service names: `amoeba.index.declare`, `amoeba.index.drop`, `amoeba.index.list`. Parameters `label`, `key`, `unique`
  (default false), `element` (`'vertex'` default, or `'edge'`). List maps carry `element`, `label`, `key`, `unique`,
  `state` (`Building`, `Ready`, `Failed`), `reason` (Failed only), `indexed` (Building only).
- Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. A property stored as `Integer` queried with `29L`, `29.0d`, `29.0f`, `(byte)29`, `BigInteger` or `BigDecimal` 29,
   and ranges whose bounds are of another numeric type than the stored values: same results as a scan (Task 4 test).
2. String ranges whose bounds or values mix supplementary characters (emoji) with U+E000 to U+FFFF characters: same
   results as a scan, which orders by `String.compareTo` (Tasks 3 and 4 tests).
3. A traversal in an open transaction that added, removed or changed indexed vertices and edges, or added a vertex of a
   new label: it sees its own writes exactly as without indexes (Task 4 and Task 5 tests).
4. `limit(1)` over an index lookup, and a traversal abandoned mid-way, end the lookup: no walk left running (Task 4 test).
5. An index dropped while a lookup is yielding: the traversal fails with a message naming the index, never repeats or
   loses elements silently; dropped before any element was yielded, the result is the scan's (Task 4 test).

---

### Task 1: AmoebaGraph label listing (in `../amoebagraph`)

**Files:**
- Modify: `../amoebagraph/src/main/scala/io/github/aspen_ddp/amoebagraph/GraphReads.scala`
- Modify: `../amoebagraph/src/main/scala/io/github/aspen_ddp/amoebagraph/GraphDatabase.scala`
- Modify: `../amoebagraph/src/main/scala/io/github/aspen_ddp/amoebagraph/GraphTransaction.scala`
- Modify: `../amoebagraph/src/main/scala/io/github/aspen_ddp/amoebagraph/impl/IndexWalks.scala`
- Modify: `../amoebagraph/docs/Design.md` (the walks: a label listing)
- Test: `../amoebagraph/src/test/scala/io/github/aspen_ddp/amoebagraph/WalkSuite.scala`

**Interfaces:**
- Produces, on `GraphReads` (so on `GraphDatabase` and `GraphTransaction`):
  - `def foreachVertexLabel(fn: String => Future[Unit]): Future[Unit]`
  - `def foreachEdgeLabel(fn: String => Future[Unit]): Future[Unit]`
  Each label once, in unsigned UTF-8 byte order, `fn` on one label at a time as the walks run theirs. A label whose
  tree is empty and not yet swept may be listed. In a transaction, also each label of a vertex (edge) the transaction
  creates that the committed listing lacks, merged in order; nothing recorded in the read set.

- [ ] **Step 1: Write the failing tests** in `WalkSuite`:
  - `"label listings yield each vertex label and each edge label once, in order"`: on `populated()`, the vertex
    listing is `Vector("a", "b", "c")`, the edge listing `Vector("x", "y")`, from the database and from a fresh
    transaction.
  - `"a transaction's label listing adds the labels of the vertices and edges it creates"`: a transaction adding a
    vertex labelled `"aa"` (between `a` and `b`) and an edge labelled `"z"` lists `Vector("a", "aa", "b", "c")` and
    `Vector("x", "y", "z")`; the database's listings are unchanged; the transaction then commits without
    `ReadConflict` after another transaction adds a vertex of label `"d"` (the listing recorded nothing).
  - `"a label listing of a new database is empty"`.
- [ ] **Step 2: Run them to verify they fail.** `cd ../amoebagraph && sbt 'testOnly *WalkSuite -- -z "label listing"'`.
  Expected: compilation fails, `foreachVertexLabel` not a member.
- [ ] **Step 3: Implement.** `IndexWalks.labels(kind: IndexKind)(fn: String => Future[Unit])` walks
  `indexes.tree(kind)` with the private `walk`, decoding each key as UTF-8 (`ObjectReads.labelKey`'s inverse). The
  database methods call it with `IndexKind.VertexLabel` / `EdgeLabel`. The transaction's: take `expanded`, collect the
  labels of the elements its operations create (as `walkApplying` finds created elements), and run the committed
  listing, calling `fn` before each committed label on every pending own label ordering below it (unsigned UTF-8
  compare), skipping own labels equal to a committed one, then the rest.
- [ ] **Step 4: Run them to verify they pass**, then `sbt test` in `../amoebagraph`. Expected: all pass.
- [ ] **Step 5: Document** in `../amoebagraph/docs/Design.md`, beside the walks: the listings, their order, that empty
  unswept labels may be listed, the transaction merge, and that they record nothing.
- [ ] **Step 6: Commit and publish.**
  `git add -A && git commit -m "Label listings: foreachVertexLabel and foreachEdgeLabel"`, then `sbt publishLocal`.

### Task 2: BlockingAspen runs index builds

**Files:**
- Modify: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/BlockingAspen.scala`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/BlockingAspenSuite.scala`

**Interfaces:**
- Produces: `BlockingAspen.awaitIndex(db: GraphDatabase, label: String, key: String, element: IndexedElement =
  IndexedElement.Vertex, state: IndexState = IndexState.Ready): PropertyIndex` (blocks, polling `listIndexes` every
  50 ms, fails after 120 s naming the index and its last state). `BlockingAspen.shared` runs tasks too.

- [ ] **Step 1: Write the failing test** `"an index declared on existing vertices builds to Ready"`: a database with
  three `person` vertices holding `email`, `Blocking.await(db.declareIndex("person", "email"))`, then
  `aspen.awaitIndex(db, "person", "email").state shouldBe IndexState.Ready` and
  `db.foreachVertexWithValue` for one email yields exactly that vertex.
- [ ] **Step 2: Run it to verify it fails.** `sbt 'testOnly *BlockingAspenSuite'`. Expected: `awaitIndex` not found,
  then (once stubbed) a timeout: no host runs the build.
- [ ] **Step 3: Implement**, as AmoebaGraph's test `SystemTaskSuite` does (its `withTaskRunner`, `deliverTasks`,
  `fastPeriods`): register `SystemTaskExecutorService` ahead of `GraphDatabase.typeFactories` in the `TestNetwork`,
  start a `SimpleDurableServiceExecutor` with `SystemTaskSuite`'s test periods and a `SystemTaskRunner` on the
  service's state pointer, turn `SystemTaskSuite.fastPeriods(true)` on for the JVM, and have the existing pump also
  hand `net.takeCapturedHostMessages()`'s `ExecuteSystemTask`s to the runner.
- [ ] **Step 4: Run it to verify it passes**, then the whole suite. Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "BlockingAspen runs Aspen system tasks: index builds"`

### Task 3: Probes from `has()` conditions

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/IndexProbe.scala`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/IndexProbeSuite.scala`

**Interfaces:**
- Produces:
  ```scala
  enum ProbeKind:                  // ranked best first
    case Equality, BoundedRange, OpenRange
  enum ProbePart:
    case Exact(value: ByteString)
    case Range(from: Option[Bound], to: Option[Bound])   // amoebagraph.Bound
  final case class Probe(key: String, kind: ProbeKind, parts: Vector[ProbePart]):
    def covers(encoded: ByteString): Boolean             // in an Exact, or within a Range (unsigned byte order)
  object IndexProbe:
    /** One probe per property key that some container can serve, in the order of the keys' first containers */
    def probes(containers: Seq[HasContainer]): Vector[Probe]
  ```
  Containers on `T.label` / `T.id` are ignored. Containers of one key are combined: equality parts intersected,
  ranges intersected; an `Equality` probe with a range container on its key keeps only its parts the range covers.

- [ ] **Step 1: Write the failing tests.** A helper `accepts(c: HasContainer, v: AnyRef) = c.getPredicate.test(v)`.
  - `"every value a predicate accepts is covered by its probe"`: seeded `scala.util.Random(42)`, 20000 iterations; a
    random stored value from the generators below and a random predicate (`eq`, `within` of 1 to 4, `gt`, `gte`, `lt`,
    `lte`, `between`, `inside`, `TextP.startingWith`) with values from the same generators; whenever `IndexProbe`
    yields a probe for the key and the predicate accepts the value, `probe.covers(ValueCodec.encode(value))`.
    Generators: every numeric type at its min, max, 0, -0.0, ±Infinity, NaN, small values, values exactly and not
    exactly representable in other types, BigDecimals of scales -3 to 6 with trailing zeros; strings mixing ASCII,
    U+00E9, U+D7FF, U+E000, U+FFFD, U+FFFF and supplementary characters (U+1F600, U+10000); `Date`; `OffsetDateTime`
    of offsets -12:00, 00:00, +05:30, +14:00 at shared instants; `UUID`; `Boolean`.
  - `"numeric equality probes one exact value per type that represents it"`: `eq(29)` yields 8 `Exact` parts
    (tags 2 to 9), `eq(300)` 7 (no Byte), `eq(0.5d)` 3 (Float, Double, BigDecimal), `eq(Long.MaxValue)` 3 (Long,
    BigInteger, BigDecimal: no Float or Double represents it exactly).
  - `"string range bounds containing a character at or above U+D800 are cut there"`: `gt("ab")` probes the
    range from `Bound(encode("a"), inclusive = true)`; `lt("a😀")` to `encode("a")` bytes `++ 0xFF`,
    exclusive.
  - `"startingWith probes the prefix's range"`, `"within drops duplicate encodings"` (`within(1, 1, 1L)` gives
    exactly the 8 parts of `eq(1)`), `"between and inside combine into one bounded range per tag"`.
  - `"conditions not served yield no probe"`: `neq`, `without`, `outside`, `TextP.containing`, `endingWith`, `regex`,
    a `List` value, a `byte[]` value, a `null` value, a `Character` (a type `ValueCodec` cannot encode).
  - `"kinds rank as specified"`: `eq` and `within` → `Equality`; `between`, `inside`, `startingWith`, `gt` with `lt`
    → `BoundedRange`; a single `gt` → `OpenRange`.
- [ ] **Step 2: Run them to verify they fail.** `sbt 'testOnly *IndexProbeSuite'`. Expected: `IndexProbe` not found.
- [ ] **Step 3: Implement `IndexProbe.probes`** per the spec, section 2. Numbers: exactness via
  `new java.math.BigDecimal(v.toString)` / `BigDecimal.valueOf` per type, encoding each representable variant with
  `ValueCodec.encode`; range bounds per tag 2 to 8 rounded outward (inexact bound → inclusive at the rounded value;
  past the type's range → open side, or no part for that tag); tag 9 the whole tag, as
  `Range(Some(Bound(Array(FormatVersion, 9), true)), Some(Bound(Array(FormatVersion, 10), false)))`. NaN predicate
  values: no part for float tags (Gremlin never accepts). Strings: the cut rule, `startingWith(p)` as
  `[encode(p), encode(p) ++ 0xFF)`. OffsetDateTime: confirm in TinkerPop 3.8.2's source (`GremlinValueComparator`,
  `Compare`) how it equates and orders; probe the instant's span of offsets (offset field from its minimum to maximum
  encoding) for both `eq` and range bounds. `ValueCodec` gains what this needs as `private[amoebagraph_tinkerpop]`
  members (tag constants, `FormatVersion` is public already); its format does not change.
- [ ] **Step 4: Run them to verify they pass.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Index probes: has() conditions to index lookups, a superset of each"`

### Task 4: Index-planned graph steps (labelled), fallback, profiling

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/IndexPlan.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/AmoebaGraphStep.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/AmoebaTinkerGraph.scala` (lookups as walks)
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/IndexUseSuite.scala`

**Interfaces:**
- Consumes: `IndexProbe.probes`, `Probe`, `ProbePart`, `ProbeKind` (Task 3); `BlockingAspen.awaitIndex` (Task 2).
- Produces:
  ```scala
  object IndexPlan:
    /** The probe to answer `label` from, with its index, or None to walk the label: the best-ranked probe (kind,
      * then fewest parts, then order) whose key has a Ready index of `element` on `label`; a unique index's
      * Equality probe ranks first */
    def choose(probes: Vector[Probe], ready: Vector[PropertyIndex], element: IndexedElement,
               label: String): Option[(Probe, PropertyIndex)]
    /** Lookups started, for tests and the indexed conformance run */
    private[amoebagraph_tinkerpop] val lookups: java.util.concurrent.atomic.AtomicLong
  ```
  `AmoebaTinkerGraph`: `private[amoebagraph_tinkerpop] def planned[E <: Element](element: IndexedElement,
  labels: Vector[String], probes: Vector[Probe], ready: Vector[PropertyIndex]): (CloseableIterator[E], String)`:
  the walk over every label in turn (index lookups or the label walk) and the plan's profile text.
  `AmoebaGraphStep` implements `org.apache.tinkerpop.gremlin.process.traversal.step.Profiling`.

- [ ] **Step 1: Write the failing tests**, each comparing `g.V()...` / `g.E()...` with the same traversal on
  `withoutStrategies(classOf[AmoebaGraphStepStrategy])` as multisets of ids, on a graph of `person` vertices
  (`name` String, `age` Integer, some `age` Long and Double, `nick` with emoji and U+E000-range strings) and `robot`
  vertices, `knows` edges with `since` Integer and `weight` Double; indexes declared and awaited `Ready` on
  `person.name`, `person.age`, `person.nick`, edge `knows.since`, unique `person.email`:
  - `"equality and within lookups answer from the index"`: `has('person','name','marko')`,
    `has('person','age',within(29, 30L))`, and `IndexPlan.lookups` grew.
  - `"numeric lookups match every numeric type"` (Review Focus 1): `has('person','age',x)` for 29 as each of
    `Byte, Short, Integer, Long, Float, Double, BigInteger, BigDecimal`, and `between(28.5d, 30L)`.
  - `"string ranges follow compareTo"` (Review Focus 2): `gt`, `lt`, `between` and `startingWith` on `nick` with
    bounds of each character class.
  - `"edge lookups answer from edge indexes"`: `g.E().has('knows','since',gte(2010))`.
  - `"a label without the index is walked, one with it looked up"`: `hasLabel('person','robot').has('name', x)`;
    the profile annotation reads `person: index name (eq, 1 parts); robot: label walk`.
  - `"Failed and absent indexes are walked"`: a unique index declared over duplicate values (awaited `Failed`), a
    dropped one, and a key never indexed: same results, no lookup counted. (`Building` is covered by
    `IndexPlan.choose`'s unit case below, as a build cannot be held.)
  - `"choose takes only Ready indexes, best kind first"`: `IndexPlan.choose` with `Building`, `Failed` and `Ready`
    definitions, and with a unique and a non-unique equality probe.
  - `"in a transaction, lookups see its own writes"` (Review Focus 3): uncommitted add, remove, and value change of
    indexed vertices and edges, then compare inside the same transaction.
  - `"limit ends the lookup"` (Review Focus 4): `has('person','age',gt(0)).limit(1)` on 200 persons, then the
    walk's future completes (as `LabelWalkSuite`'s limit test checks).
  - `"an index dropped before a lookup yields falls back; mid-lookup fails naming it"` (Review Focus 5): drop between
    supply and first `hasNext` → scan's results; drop after the first element of a 200-element lookup → the
    traversal throws an `IllegalStateException` whose message contains `person.age`.
  - `"profile reports the plan"`: `.profile()` metrics of the graph step carry annotation `amoebagraph`.
- [ ] **Step 2: Run them to verify they fail.** `sbt 'testOnly *IndexUseSuite'`. Expected: compilation fails
  (`IndexPlan`).
- [ ] **Step 3: Implement.** In `AmoebaGraphStep.supply`, when there are no ids and `IndexProbe.probes` is non-empty
  and the step has label walks (`labelWalk`): read `graph.db.listIndexes()` (one `Blocking.await`), keep `Ready`
  indexes of the step's element kind; if no probe key has one on any of the labels, take today's path. Otherwise
  `graph.planned(...)`, filtered by the containers as today; set the profile text on the metrics if `setMetrics` was
  called (`metrics.setAnnotation("amoebagraph", text)`). In `planned`, one `WalkIterator` whose walk folds over the
  labels: per label, `IndexPlan.choose` → the probe's parts in turn (`Exact` → `gtx.foreachVertexWithValue` /
  `foreachEdgeWithValue`; `Range` → `foreachVertexInRange` / `foreachEdgeInRange`), each counted in `lookups`, or the
  label walk. Per label, track whether any element was handed over; `IndexNotFound`, `IndexNotReady` or
  `IndexedValueTooLarge` before that → the label's walk; after → fail with
  `IllegalStateException(s"The index on $label.$key was dropped during a lookup")`. Profile text: labels joined by
  `"; "`, each `"<label>: index <key> (<eq|range|open-range>, <n> parts)"` or `"<label>: label walk"`.
- [ ] **Step 4: Run them to verify they pass**, then `LabelWalkSuite` and `TransactionSuite`. Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Graph steps answer has() from Ready property indexes, per label"`

### Task 5: Steps naming no label

**Files:**
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/AmoebaGraphStep.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/AmoebaTinkerGraph.scala`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/strategy/IndexUseSuite.scala`

**Interfaces:**
- Consumes: Task 1's `foreachVertexLabel` / `foreachEdgeLabel`; Task 4's `planned`.
- Produces: `AmoebaTinkerGraph.labels(element: IndexedElement): Vector[String]` (the thread's transaction's listing,
  collected).

- [ ] **Step 1: Write the failing tests**:
  - `"a step naming no label looks up indexed labels and walks the rest"`: `g.V().has('name','marko')` with `name`
    indexed on `person` only: same results as without the strategy, lookups counted, profile
    `person: index name (eq, 1 parts); robot: label walk`.
  - `"no index on the key: the full walk, no listing"`: profile `full walk`.
  - `"a label predicate other than eq or within filters the listed labels"`: `has(T.label, neq('robot'))`.
  - `"a vertex of a new label added in the transaction is found"` (Review Focus 3).
  - Edges: `g.E().has('since', 2010)` likewise.
- [ ] **Step 2: Run them to verify they fail.** Expected: lookups not counted / profile `full walk`.
- [ ] **Step 3: Implement.** When no label container chooses a walk and some probe key has a `Ready` index of the
  element kind on any label: `graph.labels(element)` filtered by every `T.label` container's predicate
  (`c.getPredicate.test(label)`), then `planned`. Otherwise today's full walk; its profile text is `full walk`.
- [ ] **Step 4: Run them to verify they pass**, then `IndexUseSuite` and `LabelWalkSuite`. Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Steps naming no label use indexes label by label"`

### Task 6: Unique and size errors

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/IndexErrors.scala` (`UniqueConstraintViolation`,
  `IndexedValueRefused`)
- Modify: `AmoebaTransaction.scala` (`doCommit`), `AmoebaTinkerGraph.scala` (`addVertex`, a size check),
  `AmoebaVertex.scala` (`property`, `addEdge`), `AmoebaEdge.scala` (`property`), `impl/ErrorText.scala` if it maps
  errors
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/IndexErrorsSuite.scala`

**Interfaces:**
- Produces:
  ```scala
  final class UniqueConstraintViolation(val label: String, val key: String, cause: UniqueValueInUse)
    extends TransactionException(cause.getMessage, cause)
  final class IndexedValueRefused(val label: String, val key: String, cause: IndexedValueTooLarge)
    extends TransactionException(cause.getMessage, cause)
  private[amoebagraph_tinkerpop] def AmoebaTinkerGraph.checkIndexedSize(element: IndexedElement, label: String,
    key: String, encoded: ByteString): Unit   // throws IllegalArgumentException
  ```
  AmoebaGraph's `UniqueValueInUse` names no element kind, so neither does `UniqueConstraintViolation` (the spec's
  mention of one is dropped in Task 9).

- [ ] **Step 1: Write the failing tests**:
  - `"a duplicate unique value fails the commit with UniqueConstraintViolation"`: unique `person.email` Ready; a second
    vertex with a held email; `tx().commit()` throws `UniqueConstraintViolation` with `label == "person"`,
    `key == "email"`. Same for a unique edge index.
  - `"an oversized value of an indexed key is refused when set"`: `indexedValueLimit` 256 default; a 300-character
    `name` on `person` with `name` indexed: `property(...)`, `addVertex(...)`, `addEdge(...)` (edge index) each throw
    `IllegalArgumentException`; on an unindexed key or label they succeed.
  - `"an index declared after the value was set refuses it at commit"`: set the value, declare the index in another
    thread, commit → `IndexedValueRefused`.
- [ ] **Step 2: Run them to verify they fail.** Expected: compilation fails.
- [ ] **Step 3: Implement.** `doCommit` matches `UniqueValueInUse` / `IndexedValueTooLarge` before its `NonFatal`
  case. `checkIndexedSize` does nothing when `encoded.size() <= db.config.indexedValueLimit`; otherwise reads
  `listIndexes()` and throws `IllegalArgumentException` naming label and key if a `Building` or `Ready` index of
  `element` covers (label, key). Call it beside each `ValueCodec.encode` of a value being set.
- [ ] **Step 4: Run them to verify they pass**, then `VertexSuite`, `EdgeSuite`, `TransactionSuite`. Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Unique and oversized indexed values: TinkerPop errors"`

### Task 7: Index management services

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/service/IndexServices.scala`
- Modify: `AmoebaTinkerGraph.scala` (`override def getServiceRegistry`)
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/service/IndexServicesSuite.scala`; a server case in
  `server/GremlinServiceSuite.scala`

**Interfaces:**
- Produces: `object IndexServices: def registry(graph: AmoebaTinkerGraph): ServiceRegistry`, three
  `Service.ServiceFactory[AnyRef, java.util.Map[String, AnyRef]]` of type `START` only, names and parameters as in
  Global Constraints; `describeParams` lists the parameters. The graph holds one registry (a `lazy val`).

- [ ] **Step 1: Write the failing tests**:
  - Embedded: `g.call("amoeba.index.declare", Map("label" -> "person", "key" -> "email", "unique" -> true))` yields one
    map with `state == "Building"` (or `Ready` on an empty label); `g.call("amoeba.index.list")` lists it, then
    `Ready` after `awaitIndex`; `element -> "edge"` declares an edge index; `amoeba.index.drop` yields the dropped
    index's map and `list` no longer has it.
  - Errors: declaring twice → exception message from `IndexAlreadyExists`; dropping an absent index → from
    `IndexNotFound`; a missing `key` or `element -> "node"` → `IllegalArgumentException` naming the parameter.
  - Server (in `GremlinServiceSuite`, open mode): a driver `Client.submit("g.call('amoeba.index.declare',
    [label:'person', key:'name'])")` then `g.call('amoeba.index.list')` returns the map; and after `awaitIndex`,
    `g.V().has('person','name','x')` is answered by the index (`IndexPlan.lookups` grew).
- [ ] **Step 2: Run them to verify they fail.** Expected: `call()` fails, service not registered.
- [ ] **Step 3: Implement.** Each service blocks (`Blocking.await`) on `graph.db`, outside the thread's transaction.
  `drop` reads `listIndexes()` to describe the index, then drops. Map keys exactly as listed; `unique` a Boolean,
  `indexed` a Long.
- [ ] **Step 4: Run them to verify they pass**, then `GremlinServiceSuite` whole. Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "call() services: declare, drop and list property indexes"`

### Task 8: Feature tests with indexes declared

**Files:**
- Create: `src/test/java/io/github/aspen_ddp/amoebagraph_tinkerpop/conformance/AmoebaIndexedFeatureTest.java`
- Create: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/conformance/AmoebaIndexedWorld.scala`
- Modify: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/conformance/AmoebaWorld.scala` (a hook for a
  graph just loaded or created)

**Interfaces:**
- Consumes: `BlockingAspen.awaitIndex`, `IndexPlan.lookups`.

- [ ] **Step 1: Write the runner and world.** `AmoebaIndexedFeatureTest` is `AmoebaFeatureTest` with `AmoebaIndexedWorld`
  bound and an `@AfterClass` asserting `IndexPlan.lookups.get() > 0`. `AmoebaIndexedWorld` extends `AmoebaWorld`: after
  loading a toy graph, it declares a non-unique index on every (label, key) its vertices and edges hold (found by a
  walk) and awaits each `Ready`; before each empty-graph scenario, it declares indexes on the (label, key) pairs the
  feature files write (found by reading the features: at least `person` `name` and `age`, `software` `name` and
  `lang`, edges `knows` and `created` `weight`). Same skips as `AmoebaFeatureTest`.
- [ ] **Step 2: Run it.** `sbt 'testOnly *AmoebaIndexedFeatureTest'` (about 5 minutes or more). Expected: the same
  scenarios pass as in `AmoebaFeatureTest`, and the `@AfterClass` passes. Any failure is a bug in Tasks 3 to 5 (a
  probe that is not a superset, or a plan that loses or repeats elements): fix it there with a regression test in
  `IndexProbeSuite` or `IndexUseSuite`.
- [ ] **Step 3: Run `AmoebaFeatureTest`.** Expected: unchanged results.
- [ ] **Step 4: Commit.** `git commit -m "Feature tests with property indexes declared"`

### Task 9: Documentation and wrap-up

**Files:**
- Modify: `docs/Design.md`, `Backlog.txt`, `CLAUDE.md`, `docs/superpowers/specs/2026-12-11-property-index-use-design.md`,
  `../Todo.txt`

- [ ] **Step 1: `docs/Design.md`**: a "Property indexes" section after "Reads and walks" (probes and the superset
  rule, per-type rules, the key choice, planning per label and the unlabelled listing, fallback and the mid-lookup
  failure, profile text, errors, services and their openness); "Label walks" no longer says there are no property
  indexes; "property indexes" removed from Not included; "Conformance" describes `AmoebaIndexedFeatureTest`;
  "Operational requirements" notes that hosts need AmoebaGraph's jar for index builds (as for its other tasks).
- [ ] **Step 2: `Backlog.txt`**: remove "Using AmoebaGraph's property indexes"; add "Authorization of index
  management" (`service.IndexServices`): the `amoeba.index.*` services are open to every connected client; add a
  permission check (e.g. an admin flag on users) when needed. Add "Index use: a cache of definitions and labels"
  (approach C of the spec) as a note.
- [ ] **Step 3: `CLAUDE.md`** layout table: `strategy` gains `IndexProbe`, `IndexPlan`; new `service` package; root
  gains `IndexErrors`; tests gain `IndexProbeSuite`, `IndexUseSuite`, `IndexErrorsSuite`, `IndexServicesSuite`,
  `AmoebaIndexedFeatureTest`.
- [ ] **Step 4: The spec**: `UniqueConstraintViolation` carries label and key only.
- [ ] **Step 5: Run everything.** `sbt test`. Expected: all pass (both feature runners included).
- [ ] **Step 6: Commit**, then mark item 3 of `../Todo.txt` done (`[DONE <date>]`, with the commit) — `Todo.txt` is
  outside any repository: edit only.
