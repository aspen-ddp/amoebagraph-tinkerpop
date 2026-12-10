# AmoebaGraph TinkerPop Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A TinkerPop 3.8 graph provider over an AmoebaGraph database, and an `amoebagraph-tinkerpop serve` command
hosting it in Gremlin Server.

**Architecture:** Element classes are light handles (id, label) that read and write through the calling thread's
`GraphTransaction` (a TinkerPop thread-local transaction). AmoebaGraph's futures are awaited; its push-based walks are
bridged to iterators. Property values and ids are encoded by this project's codecs. The server is Gremlin Server
configured in code, its graph and traversal source `g` put into its graph manager.

**Tech Stack:** Scala 3.7.3, sbt 1.11.6, AmoebaGraph 0.1-SNAPSHOT and Aspen 0.6-SNAPSHOT (publishLocal), TinkerPop
3.8.2 (`gremlin-core`, `gremlin-server`; tests: `gremlin-test`, `gremlin-driver`, `tinkergraph-gremlin`), ScalaTest
3.2.18, `junit-interface` for TinkerPop's JUnit 4 suites.

**Spec:** `docs/superpowers/specs/2026-12-10-amoebagraph-tinkerpop-design.md` (read it first; this plan argues from it).

## Global Constraints

- No code in packages under `io.github.aspen_ddp.amoebagraph` or `io.github.aspen_ddp.aspen`. Package root:
  `io.github.aspen_ddp.amoebagraph_tinkerpop`. Missing AmoebaGraph API is added in `../amoebagraph` first (its tests,
  its `docs/Design.md`), then `sbt publishLocal` there, before the step that needs it.
- Every `AspenClient` made here registers `GraphDatabase.typeFactories`.
- Never block on a thread of `client.clientContext`.
- Database creation is never done by this project's main code: `open` and `serve` load, and fail if absent.
- Quiet Scala 3 syntax, indented if/then/else; crash-only (no clean shutdown path).
- `docs/Design.md` of this project is kept current in the same commit as every change it describes (stored formats,
  features, limits, defaults, opt-outs).
- Defaults: `--host 127.0.0.1`, `--port 8182`, `--workers 256`, `--evaluation-timeout 10m` (my call: long scans).
- Each conformance opt-out: test name plus one-line reason, listed in `docs/Design.md`, section "Conformance".

## Review Focus

1. A traversal abandoned mid-walk (`g.V().limit(1)` repeated on a graph of many vertices) must not leak threads or
   pin memory per call. Test: Task 6 `abandoned walks hold no threads`, Task 11 `limit over a label walk ends it`.
2. Ids from other code paths: a vertex written by AmoebaGraph's API with `TypedId.IntId(1)` (or raw bytes) must be
   found again by the id `element.id()` returned. Test: Task 4 `ids not made here round-trip`.
3. Integral ids arriving as `Integer` from a driver find a vertex added with `1L`; `"1"` finds nothing. Test: Task 4
   unit, Task 13 `integer ids over the wire`.
4. Two application threads on one graph, a handle passed between them, a handle used after `commit()`. Test: Task 7
   `handles cross threads and commits`.
5. A remote traversal failing (unsupported value type, `ReadConflict`) reaches the driver as an error and the server
   keeps serving. Test: Task 13 `a failing request leaves the server serving`.

## File Structure (amoebagraph-tinkerpop)

```
build.sbt, project/build.properties, CLAUDE.md, README.md, docs/Design.md, Backlog.txt
src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/
  AmoebaTinkerGraph.scala        Graph; companion: open(db), open(conf), strategy registration
  AmoebaVertex.scala, AmoebaEdge.scala, AmoebaVertexProperty.scala, AmoebaProperty.scala
  AmoebaTransaction.scala        thread-local transaction over GraphTransaction
  AmoebaFeatures.scala           Graph.Features
  RawId.scala                    id of a GraphId this project did not encode
  codec/IdCodec.scala, codec/ValueCodec.scala
  impl/Blocking.scala            awaiting futures, error translation
  impl/WalkIterator.scala        push walk -> CloseableIterator
  strategy/AmoebaGraphStep.scala, strategy/AmoebaGraphStepStrategy.scala
  server/GremlinService.scala    Gremlin Server configured in code
  cmdline/TinkerpopArgs.scala, cmdline/Main.scala
src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/
  BlockingAspen.scala            real-threaded in-memory Aspen, blocking-friendly
  BoundarySuite.scala, ...Suite.scala per task
  conformance/AmoebaGraphProvider.scala, StructureSuite.scala, FeatureSuite.scala (+ World)
```

---

### Task 1: AmoebaGraph publishes its test fixtures

Repository: `../amoebagraph`.

**Files:**
- Modify: `../amoebagraph/build.sbt` (settings block)
- Modify: `../amoebagraph/docs/Design.md:16-17` ("What it is")

**Interfaces:**
- Produces: artifact `io.github.aspen-ddp:amoebagraph_3:0.1-SNAPSHOT` with a `tests` jar holding `GraphTestSuite`.

- [ ] **Step 1:** Add `Test / publishArtifact := true` and `Test / packageDoc / publishArtifact := false` to the
  settings (as `../aspen/build.sbt:45-48`).
- [ ] **Step 2:** In `docs/Design.md`, replace "A TinkerPop frontend is meant to be built on top as a separate
  project." with "The TinkerPop frontend is a separate project, `amoebagraph-tinkerpop`."
- [ ] **Step 3:** Run `sbt publishLocal` in `../amoebagraph`. Expected: `ls ~/.ivy2/local/io.github.aspen-ddp/amoebagraph_3/0.1-SNAPSHOT/jars/` shows `amoebagraph_3.jar` and `amoebagraph_3-tests.jar`.
- [ ] **Step 4:** Commit in `../amoebagraph`: `git commit -am "Publish the test fixtures; Design names the TinkerPop project"` (with the Co-Authored-By line).

### Task 2: Project skeleton, boundary test, blocking test fixture

**Files:**
- Create: `build.sbt`, `project/build.properties` (`sbt.version=1.11.6`), `CLAUDE.md`, `docs/Design.md`, `.gitignore` (`target/`, `project/target/`, `project/project/`)
- Create: `src/test/scala/.../BlockingAspen.scala`, `src/test/scala/.../BoundarySuite.scala`, `src/test/scala/.../BlockingAspenSuite.scala`

**Interfaces:**
- Produces (test code):
  ```scala
  final class BlockingAspen:            // one in-memory Aspen system on real threads
    def client: AspenClient
    /** Unique name, default config with `config` applied, blocks until created and settled */
    def newDatabase(config: DatabaseConfig => DatabaseConfig = identity): GraphDatabase
    def shutdown(): Unit
  object BlockingAspen:
    lazy val shared: BlockingAspen      // one per test JVM, for the conformance suites
  ```

- [ ] **Step 1: build.sbt.** As `../amoebagraph/build.sbt` (name `amoebagraph-tinkerpop`, same org, scala, scalac
  options, the two Aspen `Test / testOptions` lines) without protobuf. Dependencies: `amoebagraph` 0.1-SNAPSHOT
  `"compile->compile;test->test"`, `aspen` `"compile->compile;test->test"`, `gremlin-core` and `gremlin-server` 3.8.2;
  test: `gremlin-test`, `gremlin-driver`, `tinkergraph-gremlin` 3.8.2, scalatest 3.2.18,
  `"com.github.sbt" % "junit-interface" % "0.13.3"`. Add `Test / fork := true` (TinkerPop's suites and Netty
  prefer a clean JVM). `sbt compile` must succeed; a Netty eviction warning is expected and is Task 3's subject.
- [ ] **Step 2: CLAUDE.md.** Modelled on `../amoebagraph/CLAUDE.md`: overview (pointing at the spec and
  `docs/Design.md`), "AmoebaGraph and Aspen are libraries here" (publishLocal after every change to either; ordinary
  user; the package rule; `GraphDatabase.typeFactories`; no Aspen types of its own, so hosts need only AmoebaGraph's
  jar), layout table from this plan's File Structure, build and test commands, development rules (Global Constraints).
- [ ] **Step 3: docs/Design.md skeleton.** Sections: What it is; Identifiers; Property values; Elements and
  transactions; Reads and walks; Server; Conformance; Operational requirements. Fill "What it is" from the spec's
  Intent; later tasks fill the rest.
- [ ] **Step 4: Write `BoundarySuite`.** Modelled on `../amoebagraph/src/test/.../AspenBoundarySuite.scala` (copy its
  comment-skipping scan). Tests: `no package under amoebagraph or aspen` over `src/main` and `src/test` (regex on
  `package io.github.aspen_ddp.amoebagraph` followed by `.` or end, and `...aspen_ddp.aspen`); `main code uses neither
  Aspen's server nor the aspen program` over `src/main` only (test code may use `aspen.server.host` for the fixture,
  my call); `main code uses no AmoebaGraph impl` (`amoebagraph\.impl\b`) over `src/main`.
- [ ] **Step 5: Write `BlockingAspenSuite`** (plain `AnyFunSuite`, blocking):
  ```scala
  test("a database is created, written and read by blocking calls from the test thread"):
    val aspen = BlockingAspen()
    try
      val db = aspen.newDatabase()
      val tx = db.newTransaction()
      val id = TypedId.LongId(1).toGraphId
      tx.addVertex(id, "person", Map("name" -> ByteString.copyFromUtf8("a")))
      Await.result(tx.commit(), 30.seconds)
      Await.result(db.getVertex(id), 30.seconds) shouldBe Some(Vertex(id, "person"))
    finally aspen.shutdown()
  test("concurrent committing transactions on several threads all complete"):
    // 8 threads, each 20 commits of one vertex each; every vertex readable afterwards
  ```
- [ ] **Step 6:** Run `sbt 'testOnly *BlockingAspenSuite'`. Expected: FAIL (no `BlockingAspen`).
- [ ] **Step 7: Implement `BlockingAspen`.** A `TestNetwork` built directly (not `IntegrationTestSuite`, whose serial
  execution context cannot be blocked on): `new TestNetwork(ec, GraphDatabase.typeFactories, threading = _ => new
  StoreThreadPool(maxThreads = 3), hostOptions = TestNetwork.HostOptions(clientStatusCache = true))`, `ec` a fixed
  pool of 16 daemon threads (`ExecutionContext.fromExecutorService`). A daemon thread calls `net.handleEvents()` every
  10 ms (runs the client driver's timers and join-ceiling renewal, which a lockstep test drives itself). `newDatabase`
  creates `GraphDatabase.create(client, s"db-$n", DatabaseConfig(pool, pool))` with
  `pool = PoolObjectAllocatorId(net.radicle.poolId)`, then awaits `net.waitForTransactionsToComplete()`.
  `shutdown`: `client.shutdown()`, stop the pump, shut the pool. See `ThreadedHungDeviceSuite` in Aspen for the
  real-threaded precedent.
- [ ] **Step 8:** Run `sbt 'testOnly *BlockingAspenSuite *BoundarySuite'`. Expected: PASS. **If the blocking suite
  cannot be made to pass, stop and report**: the conformance plan depends on blocking calls against an in-memory
  Aspen, and the fix belongs in Aspen's fixtures.
- [ ] **Step 9:** `git add -A && git commit -m "Skeleton, boundary test, blocking in-memory Aspen fixture"`.

### Task 3: Gremlin Server beside Aspen (the Netty check)

**Files:**
- Create: `src/main/scala/.../server/GremlinService.scala`
- Test: `src/test/scala/.../server/GremlinServiceSuite.scala`
- Modify: `build.sbt` (only if the fallback is needed), `docs/Design.md` (Server; Operational requirements)

**Interfaces:**
- Produces:
  ```scala
  object GremlinService:
    final case class Options(host: String = "127.0.0.1", port: Int = 8182, workers: Int = 256,
                             evaluationTimeout: FiniteDuration = 10.minutes)
    /** Starts Gremlin Server serving `graph` as "graph", with traversal source "g". Blocks until it listens */
    def start(graph: Graph, options: Options): GremlinServer
  ```

- [ ] **Step 1: Write the failing test** `serves a TinkerGraph while an Aspen system runs in the same JVM`: start a
  `BlockingAspen`, create a database and commit a vertex through it; start `GremlinService` on a free port (bind a
  `ServerSocket(0)` to find one) with `TinkerGraph.open()`; connect with `Cluster.build("127.0.0.1").port(p).create()`
  and `traversal().withRemote(DriverRemoteConnection.using(cluster, "g"))`; `g.addV("x").iterate()`;
  `g.V().count().next()` is `1L`; the Aspen database is still readable afterwards (blocking `getVertex`). Second test
  `listens on 127.0.0.1 by default`: `Options().host == "127.0.0.1"` and connecting to a non-loopback address of the
  machine (if any) is refused.
- [ ] **Step 2:** Run it. Expected: FAIL (no `GremlinService`).
- [ ] **Step 3: Implement `GremlinService.start`.** Build `org.apache.tinkerpop.gremlin.server.Settings` in code: host,
  port, `gremlinPool = workers`, `evaluationTimeout` in ms, serializers GraphBinary (and GraphSON v3 only if Step 4
  shows the driver needs it), no `graphs` file entries, no Groovy script engine (use the `gremlin-lang` engine if the
  server insists on one). `new GremlinServer(settings).start().join()`, then on its `ServerGremlinExecutor`'s
  `GraphManager`: `putGraph("graph", graph)` and `putTraversalSource("g", graph.traversal())`. Check whether
  `gremlin-groovy` can be excluded from `gremlin-server`'s dependencies with the tests still passing; exclude it if so
  and say which in `docs/Design.md`.
- [ ] **Step 4:** Run the test. Expected: PASS. If it fails on Netty (`NoSuchMethodError`, `ClassNotFoundException`
  under `io.netty`), apply the spec's fallbacks in order and rerun: (1) `dependencyOverrides` forcing every
  `io.netty` module to Aspen's 4.2.19.Final; (2) shading Gremlin Server's Netty with sbt-assembly into a relocated
  package; (3) stop and report before trying a separate class loader. Record which held in `docs/Design.md`
  ("Operational requirements").
- [ ] **Step 5:** Commit: `"Gremlin Server configured in code, beside an Aspen client"`.

### Task 4: Ids

**Files:**
- Create: `src/main/scala/.../RawId.scala`, `src/main/scala/.../codec/IdCodec.scala`
- Test: `src/test/scala/.../codec/IdCodecSuite.scala`
- Modify: `docs/Design.md` (Identifiers)

**Interfaces:**
- Produces:
  ```scala
  final case class RawId(bytes: ByteString)       // toString: "raw:" + hex
  object IdCodec:
    /** Some for Byte, Short, Integer, Long (LongId), String (StringId), UUID (UuidId), RawId (its bytes), an
      * Element (its id, recursively); None for any other type */
    def toGraphId(id: Any): Option[GraphId]
    /** Long, String or UUID for what toGraphId makes; RawId for anything else (IntId, FloatId, DoubleId included) */
    def fromGraphId(id: GraphId): AnyRef
    def isSupported(id: Any): Boolean
    def generate(): GraphId                        // UuidId of a random UUID
  ```

- [ ] **Step 1: Write the failing tests:** `integral types share one id` (`toGraphId(1.toByte) == toGraphId(1.toShort)
  == toGraphId(1) == toGraphId(1L) == Some(TypedId.LongId(1).toGraphId)`); `string "1" differs from 1`; `uuid
  round-trips`; `fromGraphId(toGraphId(x).get) == x` for `7L`, `"a"`, a UUID; `floats, doubles and other objects are
  refused` (`toGraphId(1.0)`, `toGraphId(1.0f)`, `toGraphId(new Object)` are `None`); `ids not made here round-trip`:
  for `TypedId.IntId(1).toGraphId`, `TypedId.DoubleId(2.5).toGraphId` and `GraphId(ByteString.copyFrom(Array[Byte](1, 2)))`,
  `fromGraphId` is a `RawId` and `toGraphId(fromGraphId(g)) == Some(g)`; `generated ids are distinct UUIDs`.
- [ ] **Step 2:** Run `sbt 'testOnly *IdCodecSuite'`. Expected: FAIL (not defined).
- [ ] **Step 3: Implement** with `TypedId` and `TypedId.decode`.
- [ ] **Step 4:** Run it. Expected: PASS.
- [ ] **Step 5:** Write `docs/Design.md` "Identifiers" from the spec section and these rules. Commit: `"Ids"`.

### Task 5: Property value encoding

**Files:**
- Create: `src/main/scala/.../codec/ValueCodec.scala`
- Test: `src/test/scala/.../codec/ValueCodecSuite.scala`
- Modify: `docs/Design.md` (Property values: the format, byte by byte)

**Interfaces:**
- Produces:
  ```scala
  object ValueCodec:
    val FormatVersion: Byte = 1
    def isSupported(value: Any): Boolean
    /** Fails IllegalArgumentException (TinkerPop's Property.Exceptions.dataTypeOfPropertyValueNotSupported) */
    def encode(value: Any): ByteString
    /** A value not in this format (no version byte 1, unknown tag, malformed) decodes as its raw Array[Byte] */
    def decode(bytes: ByteString): AnyRef
  ```

Format (my call, fixed here): byte 0 = `FormatVersion`; byte 1 = tag; then the payload. Tags: 1 Boolean (0/1),
2 Byte, 3 Short, 4 Integer, 5 Long (big-endian two's complement with the sign bit flipped), 6 Float, 7 Double (IEEE
bits, normalised as `TypedId` does; positive: sign bit flipped; negative: all bits inverted), 8 BigInteger (sign
byte 0 negative / 1 zero / 2 positive, then 4-byte big-endian magnitude length and magnitude; for negatives, length
and magnitude bytes inverted), 9 BigDecimal (`stripTrailingZeros`, then scale as Int and unscaled value as tag 8's
payload: canonical, **not** order-preserving, documented as such; the index work revisits it), 10 String (UTF-8),
11 UUID (16 bytes, each long with the sign bit flipped), 12 `java.util.Date` (epoch millis as tag 5), 13
`OffsetDateTime` (epoch second as tag 5, nano as 4-byte big-endian, offset seconds as tag 4: orders by instant),
14 `byte[]` (raw), 20 List, 21 Set, 22 Map (element count as 4-byte big-endian, then each element, or key then
value, as a 4-byte length plus a full nested encoding without the version byte). Set elements and map entries are
sorted by their encoded bytes, so equal collections give equal bytes. Further `java.time` types are added by Task 12
only if the feature tests need them, with the next free tags.

- [ ] **Step 1: Write the failing tests:** `every type round-trips` (one or more values per tag, including empty
  string, `Long.MinValue`, `Double.NaN`, nested `List(Map("a" -> Set(1)))`); `equal values encode equally` (`-0.0`
  and `0.0`, two NaNs, two `Set`s in different insertion orders, `BigDecimal("1.0")` and `BigDecimal("1.00")`);
  `scalar order is byte order`: for each order-preserving tag, a sorted list of values (negatives, zero, positives,
  extremes; strings with non-ASCII; dates before 1970) encodes to a list sorted by unsigned byte comparison
  (`java.util.Arrays.compareUnsigned`); `unsupported types are refused` (`new Object`, `'c'`, `null`) with
  `IllegalArgumentException`; `foreign bytes decode raw` (`ByteString.copyFromUtf8("hello")` decodes to the bytes of
  "hello"; a version-1 value with tag 99 too).
- [ ] **Step 2:** Run `sbt 'testOnly *ValueCodecSuite'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run it. Expected: PASS.
- [ ] **Step 5:** Document the format in `docs/Design.md` "Property values" (it is a stored format). Commit: `"Property value encoding"`.

### Task 6: Awaiting and walk iterators

**Files:**
- Create: `src/main/scala/.../impl/Blocking.scala`, `src/main/scala/.../impl/WalkIterator.scala`
- Test: `src/test/scala/.../impl/WalkIteratorSuite.scala`

**Interfaces:**
- Produces:
  ```scala
  object Blocking:
    val Timeout: FiniteDuration = 5.minutes        // longer than AmoebaGraph's 2 min unknown-outcome deadline
    def await[T](f: Future[T]): T                  // the future's own exception on failure; TimeoutException after Timeout
  object WalkIterator:
    /** The walk starts on the first hasNext. At most one element is handed over at a time */
    def apply[A](walk: (A => Future[Unit]) => Future[Unit]): CloseableIterator[A]   // TinkerPop's CloseableIterator
    def ofSeq[A](elements: Seq[A]): CloseableIterator[A]
  ```

Algorithm (not determined by the signature): one-slot handover. `fn(a)` stores `a` with a fresh `Promise[Unit]` in the
slot and returns that promise's future; `hasNext` waits (on the consumer thread, `Blocking`'s timeout) until the
slot is filled, the walk's future completes, or it fails; `next` takes the element and completes the previous
element's promise, letting the walk continue. `close` fails the pending promise with a private `WalkClosed` and marks
the iterator done; a walk failing with `WalkClosed` is not reported. A walk's own failure is rethrown from `hasNext`.

- [ ] **Step 1: Write the failing tests** (on a fake walk over `0 until n` running its `fn` on a separate executor):
  `yields every element in order`; `never runs ahead by more than one element` (the fake records the highest index
  handed over; after `next()` k times it is at most k+1); `a failing walk fails hasNext`; `close ends the walk` (the
  walk's future completes after `close()`); `abandoned walks hold no threads`: 1000 iterators each read one element
  of a 100-element walk and are dropped without close; the JVM's live thread count afterwards is within 5 of before
  (`Thread.activeCount`), the fake's executor having had nothing blocked on it.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run. Expected: PASS.
- [ ] **Step 5:** Commit: `"Awaiting futures; walks as iterators"`.

### Task 7: The graph, vertices and transactions

**Files:**
- Create: `AmoebaTinkerGraph.scala`, `AmoebaVertex.scala`, `AmoebaVertexProperty.scala`, `AmoebaTransaction.scala`, `AmoebaFeatures.scala` (all under `src/main/scala/.../`)
- Test: `src/test/scala/.../VertexSuite.scala`, `src/test/scala/.../TransactionSuite.scala`
- Modify: `docs/Design.md` (Elements and transactions)

**Interfaces:**
- Consumes: `IdCodec`, `ValueCodec`, `Blocking`, `WalkIterator` (Tasks 4–6).
- Produces:
  ```scala
  final class AmoebaTinkerGraph private (val db: GraphDatabase, conf: Configuration,
                                         onClose: () => Unit) extends Graph
    // Graph API; plus, for the strategy and edges:
    private[amoebagraph_tinkerpop] def gtx: GraphTransaction          // this thread's, opening it (readWrite)
    private[amoebagraph_tinkerpop] def wrote(): Unit                  // marks this thread's transaction as writing
    private[amoebagraph_tinkerpop] def verticesWithLabels(labels: Set[String]): CloseableIterator[Vertex]
  object AmoebaTinkerGraph:
    def open(db: GraphDatabase): AmoebaTinkerGraph
  final class AmoebaVertex(graph: AmoebaTinkerGraph, val gid: GraphId, label: String) extends Vertex
  final class AmoebaVertexProperty[V](vertex: AmoebaVertex, key: String, value: V) extends VertexProperty[V]
  final class AmoebaTransaction(graph: AmoebaTinkerGraph) extends AbstractThreadLocalTransaction
  object AmoebaFeatures                       // a Graph.Features instance
  ```

Rules the tests pin (from the spec): handles read and write through `graph.gtx` (the calling thread's transaction);
`addVertex` with a supplied id reads it first in the transaction and fails
`Graph.Exceptions.vertexWithIdAlreadyExists` if present; without one uses `IdCodec.generate()`; unsupported id type
fails `Vertex.Exceptions.userSuppliedIdsOfThisTypeNotSupported`; default label `Vertex.DEFAULT_LABEL`; a read through
a handle whose vertex is gone fails `Element.Exceptions.elementAlreadyRemoved`; `VertexProperty.properties()` is
empty and `property(k, v)` fails `VertexProperty.Exceptions.metaPropertiesNotSupported`; cardinality other than
`single` fails `VertexProperty.Exceptions.multiPropertiesNotSupported`; `null` values fail
`Property.Exceptions.propertyValueCanNotBeNull`; AmoebaGraph's size errors (`IdTooLarge`, `LabelTooLarge`,
`PropertyKeyTooLarge`, `PropertyValueTooLarge`) become `IllegalArgumentException` with their message and cause.
Commit with no writes on this thread's transaction discards it; with writes, `Blocking.await(gtx.commit())`, any
failure (`ReadConflict`, `TooManyCollisions`, `CommitOutcomeUnknown`, `IdAlreadyInUse`, `TransactionTooLarge`) thrown
as `TransactionException(message, cause)`. Rollback discards. Equality and hash by id (`ElementHelper`); strings by
`StringFactory`. `close()` rolls back this thread's transaction and runs `onClose` (no-op for `open(db)`).
`graph.vertices(ids*)`: no ids, a walk of `foreachVertex`; ids (values or `Vertex`es), `getVertex` each, absent ones
skipped. `compute`, `variables` fail with TinkerPop's unsupported exceptions. Register the provider's strategies in
the companion's initialiser (Task 11 adds them); the class's constructor is private so the companion always loads.

Features (`AmoebaFeatures`): graph: transactions, persistence on; concurrent access on (several graph
instances over one database, which AmoebaGraph supports); threaded transactions, computer, variables off, `supportsNullPropertyValues` off. Vertex: add/remove vertices and properties on; multi-properties,
meta-properties off; user-supplied ids, numeric, string, UUID ids on; any-ids, custom-ids off; `willAllowId` is
`IdCodec.isSupported`. Edge: same id flags; add/remove on. Property data types: each `supports*Values` on exactly
for the types Task 5 encodes (maps, uniform and mixed lists on; serializable values, `supportsCharValues` off).

- [ ] **Step 1: Write the failing tests** in `VertexSuite` (each test opens `AmoebaTinkerGraph.open(aspen.newDatabase())`
  on a suite-wide `BlockingAspen`): `added vertex is read back after commit` (id `1L`, label, two properties of
  different types, `g.V(1).values("name")`); `generated ids are UUIDs`; `integer id finds the long-id vertex`
  (`addVertex(T.id, 1L)`, then `graph.vertices(Integer.valueOf(1))` finds it); `duplicate id fails at once`;
  `float id is refused`; `property set, read, removed`; `cardinality list is refused`; `meta-properties are refused`;
  `null value is refused`; `oversized value fails IllegalArgumentException` (a database made with a small
  `absoluteValueLimit` through `newDatabase(_.copy(absoluteValueLimit = 1024))`);
  `removed vertex handle fails elementAlreadyRemoved`; `vertices with no ids walks all` (50 vertices). In
  `TransactionSuite`: `rollback discards`; `read-only commit never conflicts` (thread A reads vertex v, thread B
  changes v and commits, A commits without error); `write conflict fails TransactionException with ReadConflict cause`
  (A reads v's property, B sets it and commits, A sets another vertex's property and commits: fails, cause
  `ReadConflict`); `handles cross threads and commits` (a handle made on thread A is read on thread B after A
  committed, and on A after a second commit, both seeing the committed value; B's uncommitted write is not seen by A).
- [ ] **Step 2:** Run `sbt 'testOnly *VertexSuite *TransactionSuite'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run. Expected: PASS.
- [ ] **Step 5:** Write "Elements and transactions" in `docs/Design.md`. Commit: `"Graph, vertices, transactions"`.

### Task 8: Edges

**Files:**
- Create: `src/main/scala/.../AmoebaEdge.scala`, `src/main/scala/.../AmoebaProperty.scala`
- Modify: `AmoebaVertex.scala`, `AmoebaTinkerGraph.scala`
- Test: `src/test/scala/.../EdgeSuite.scala`

**Interfaces:**
- Produces:
  ```scala
  final class AmoebaEdge(graph: AmoebaTinkerGraph, val edge: io.github.aspen_ddp.amoebagraph.Edge) extends Edge
  final class AmoebaProperty[V](element: AmoebaEdge, key: String, value: V) extends Property[V]
  // AmoebaTinkerGraph: edges(ids*); private[amoebagraph_tinkerpop] def edgesWithLabels(labels: Set[String]): CloseableIterator[Edge]
  ```

Rules: `addEdge` reads both endpoint vertices in the transaction first and fails
`Graph.Exceptions.elementNotFound(classOf[Vertex], id)` if either is absent; a supplied edge id already in use fails
`Graph.Exceptions.edgeWithIdAlreadyExists`; without a supplied id, `IdCodec.generate()`; edge label required (TinkerPop's `ElementHelper.validateLabel`).
`vertex.edges(direction, labels*)` and `vertex.vertices(...)` walk `gtx.foreachEdge(gid, direction, labels.toSet)`
through `WalkIterator`; TinkerPop `Direction` maps one-to-one to AmoebaGraph's.

- [ ] **Step 1: Write the failing tests:** `added edge is read back with its properties`; `addEdge to a missing vertex
  fails at once`; `duplicate edge id fails at once`; `out, in and both edges and vertices, by label`; `self-loop comes
  twice from bothE and both`; `edge property set and removed`; `removing a vertex removes its edges` (after commit,
  `g.E().count()` is 0, and the other end's `bothE()` is empty); `removed edge handle fails elementAlreadyRemoved`;
  `edges with no ids walks all` (30 edges).
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run. Expected: PASS.
- [ ] **Step 5:** Commit: `"Edges"`.

### Task 9: Opening from a configuration

**Files:**
- Modify: `AmoebaTinkerGraph.scala` (companion)
- Test: `src/test/scala/.../OpenSuite.scala`
- Modify: `docs/Design.md` (Operational requirements: the keys)

**Interfaces:**
- Produces:
  ```scala
  object AmoebaTinkerGraph:
    val ClientConfigKey = "amoebagraph.client-config"          // path of the Aspen client configuration file
    val DatabaseKey = "amoebagraph.database"                   // database name
    val NetworkCacheDirKey = "amoebagraph.network-cache-dir"   // optional
    def open(conf: Configuration): AmoebaTinkerGraph            // static forwarder, for GraphFactory
  ```

`open(conf)`: missing `ClientConfigKey` or `DatabaseKey` fails `IllegalArgumentException` naming the key, before any
I/O. Then `ClientSession.open(path, None)`, `ClientSession.createAspenClient(session, cacheDir,
GraphDatabase.typeFactories)`, `network.startIoThread(client)`, `Blocking.await(GraphDatabase.load(client, name))`
(`NoSuchDatabase` thrown as `IllegalArgumentException(s"No AmoebaGraph database named '$name'")`). `onClose` shuts
the client down. `configuration()` returns `conf`; for `open(db)`, a configuration holding `gremlin.graph` and the
database's UUID.

- [ ] **Step 1: Write the failing tests:** `missing database key fails naming it`; `missing client config key fails
  naming it`; `GraphFactory finds the static open` (`GraphFactory.open(conf)` with `gremlin.graph` set to the class
  name and no `amoebagraph.database` fails with our `IllegalArgumentException`, proving the forwarder is reached).
  Loading through a real client is exercised by Task 15's manual run.
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run. Expected: PASS.
- [ ] **Step 5:** Commit: `"Opening a graph from a configuration"`.

### Task 10: Structure suite conformance

**Files:**
- Create: `src/test/scala/.../conformance/AmoebaGraphProvider.scala`, `src/test/java/.../conformance/AmoebaStructureStandardTest.java` (Java: `@RunWith`/`@GraphProviderClass` are simplest there; mixed Scala/Java compiles in sbt)
- Modify: `AmoebaTinkerGraph.scala` (opt-in and opt-out annotations), `docs/Design.md` (Conformance)

**Interfaces:**
- Produces: `AmoebaGraphProvider extends AbstractGraphProvider`, reused by Task 12.

`AmoebaGraphProvider`, modelled on `tinkergraph-gremlin` 3.8.2's `TinkerGraphProvider` (read its sources from the jar):
`getBaseConfiguration` returns `gremlin.graph` and the test's graph name; `openTestGraph(conf)`
overrides the factory path and calls `AmoebaTinkerGraph.open(BlockingAspen.shared.newDatabase())`; `clear` closes the
graph (a new database per test, never deletion); `getImplementations` lists the element classes; `convertId` maps
TinkerPop's test ids to `Long`. The graph class carries `@Graph.OptIn(Graph.OptIn.SUITE_STRUCTURE_STANDARD)`.

- [ ] **Step 1:** Write `AmoebaStructureStandardTest` (`@RunWith(StructureStandardSuite.class)
  @GraphProviderClass(provider = AmoebaGraphProvider.class, graph = AmoebaTinkerGraph.class)`) and the provider.
- [ ] **Step 2:** Run `sbt 'testOnly *AmoebaStructureStandardTest'`. Expected: failures to triage.
- [ ] **Step 3:** For each failure: fix the provider when TinkerPop's expectation is within the spec; else opt out
  with `@Graph.OptOut(test, method, reason)` (if Scala 3 rejects repeated Java annotations, use the
  `@Graph.OptOuts(Array(...))` container) and add the test and reason to `docs/Design.md` "Conformance". A failure
  that would need a spec change (a feature declared differently) is reported, not opted out.
- [ ] **Step 4:** Run again. Expected: PASS (failures 0, opted-out tests skipped).
- [ ] **Step 5:** Commit: `"Structure suite"`.

### Task 11: Label walks for hasLabel

**Files:**
- Create: `src/main/scala/.../strategy/AmoebaGraphStep.scala`, `src/main/scala/.../strategy/AmoebaGraphStepStrategy.scala`
- Modify: `AmoebaTinkerGraph.scala` (registration), `docs/Design.md` (Reads and walks)
- Test: `src/test/scala/.../strategy/LabelWalkSuite.scala`

**Interfaces:**
- Consumes: `verticesWithLabels`, `edgesWithLabels` (Tasks 7, 8).
- Produces: `AmoebaGraphStepStrategy.instance()` (a `ProviderOptimizationStrategy`), registered with
  `TraversalStrategies.GlobalCache.registerStrategies(classOf[AmoebaTinkerGraph], ...)`.

Modelled on `TinkerGraphStepStrategy` and `TinkerGraphStep`: replace each `GraphStep` with an `AmoebaGraphStep`
(a `HasContainerHolder`), folding in the `HasStep`s that follow it. Its iterator: ids given, as before; else, if a
folded container is on `T.label` with `eq` or `within`, the union of the label walks of those labels; else the full
walk. Every folded container is still applied as a filter to what the iterator yields.

- [ ] **Step 1: Write the failing tests:** `hasLabel uses the label walk` (`g.V().hasLabel("a").explain()` shows
  `AmoebaGraphStep`, and the result equals the same traversal with the strategy removed
  `g.withoutStrategies(classOf[AmoebaGraphStepStrategy])`, on 20 `a` and 20 `b` vertices); `hasLabel within two
  labels`; `has without label still filters`; `edges by label`; `limit over a label walk ends it`
  (`g.V().hasLabel("a").limit(1)` 200 times; thread count stable as in Task 6).
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run, and rerun Task 10's suite. Expected: PASS both.
- [ ] **Step 5:** Commit: `"Label walks for hasLabel"`.

### Task 12: Process feature tests conformance

**Files:**
- Create: `src/test/java/.../conformance/AmoebaFeatureTest.java`, `src/test/scala/.../conformance/AmoebaWorld.scala`
- Modify: `ValueCodec.scala` (only types the tests need), `docs/Design.md` (Conformance), `AmoebaTinkerGraph.scala`

Modelled on `tinkergraph-gremlin` 3.8.2's `TinkerGraphFeatureTest` and `TinkerWorld` (read their sources): the
Cucumber runner over `gremlin-test`'s feature files, with tags excluding `@GraphComputerOnly`, `@MultiProperties`,
`@MetaProperties`, `@AllowNullPropertyValues` and any other tag for a feature declared off. `AmoebaWorld`: one
database per `LoadGraphWith.GraphData` (modern, classic, crew, grateful, sink), each loaded once per JVM through
`AmoebaGraphProvider`'s loader; an empty graph per scenario from a new database; `convertIdToScript` as
TinkerGraph's for `Long` ids. Skipped scenarios are declared in `AmoebaWorld` by name with a reason.

- [ ] **Step 1:** Write the runner and world.
- [ ] **Step 2:** Run `sbt 'testOnly *AmoebaFeatureTest'`. Expected: failures to triage.
- [ ] **Step 3:** Triage as Task 10 Step 3. Accepted reasons to skip: an assumed result order AmoebaGraph does not
  give; a scan too slow for the suite; a value type the spec does not encode. Add a `java.time` type to `ValueCodec`
  (next free tag, tests in `ValueCodecSuite`, format in `docs/Design.md`) where scenarios need it.
- [ ] **Step 4:** Run again. Expected: PASS (failures 0).
- [ ] **Step 5:** Commit: `"Process feature tests"`.

### Task 13: The serve command

**Files:**
- Create: `src/main/scala/.../cmdline/TinkerpopArgs.scala`, `src/main/scala/.../cmdline/Main.scala`
- Test: `src/test/scala/.../server/ServeSuite.scala`
- Modify: `docs/Design.md` (Server), `README.md`

**Interfaces:**
- Consumes: `GremlinService.start(graph, options)` (Task 3), `AmoebaTinkerGraph.open(db)`.
- Produces:
  ```scala
  case class TinkerpopArgs(mode: String = "", client: ClientArgs = ClientArgs(), name: String = "",
                           server: GremlinService.Options = GremlinService.Options()) extends ProgramArgs[TinkerpopArgs]
  object Main extends CommandLineProgram[TinkerpopArgs]("amoebagraph-tinkerpop")
    // Commands: serve <database-name>; list
  ```

`serve`: as `amoebafs serve` (`../amoebafs/.../cmdline/Main.scala` `run_amoebafs`): options `clientConfigArg`,
`bootstrapHostOption`, `networkCacheDirOption`, `--host`, `--port`, `--workers`, `--evaluation-timeout`;
`configureLogging()`; `createAspenClient(session, cacheDir, GraphDatabase.typeFactories)`; `startIoThread`; load
with a 10 s await, `NoSuchDatabase` printing `Error: database '<name>' not found` and exiting 1; start
`GremlinService`; print `AmoebaGraph Gremlin Server listening on <host>:<port>, database <name>`; if `--host` is not
a loopback address, also print `Warning: no authentication; anyone who can reach <host>:<port> can read and change
the database`; join the main thread. `list`: as `amoebagraph list`.

- [ ] **Step 1: Write the failing tests** (server started with `GremlinService.start(AmoebaTinkerGraph.open(db), ...)`
  on a free port, driver as Task 3): `sessionless requests commit` (`g.addV("p").property(T.id, 5L).iterate()`, then a
  blocking `db.getVertex` finds it); `remote transaction commits and rolls back` (`g.tx()`: begin, add, rollback,
  absent; begin, add, commit, present); `integer ids over the wire` (vertex added with `1L`; `g.V(1)` with an `Integer`
  finds it, `g.V("1")` does not); `a failing request leaves the server serving` (a property with an unsupported value,
  e.g. a `Character`, fails on the client with an error; the next `g.V().count()` succeeds); `parses serve options`
  (`Main.buildParser` on `serve --port 9000 --host 0.0.0.0 name` gives those values; with none, the defaults).
- [ ] **Step 2:** Run. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** Run. Expected: PASS.
- [ ] **Step 5:** README: what it is, `amoebagraph create` first, embedded use (`AmoebaTinkerGraph.open`, the type
  registration, the never-block-on-the-client-context rule), `serve` with its options and the no-authentication
  warning, a Gremlin driver example in Java and Python. Commit: `"serve command"`.

### Task 14: Backlog, documents, full run

**Files:**
- Modify: `Backlog.txt`, `docs/Design.md`, `README.md`

- [ ] **Step 1:** Add backlog items, in the existing format: "Server authentication and TLS" (Gremlin Server's
  authenticator and SSL settings; `--host` default stays loopback until then) and "Threaded transactions"
  (`createThreadedTx`: a `GraphTransaction` shared by threads; AmoebaGraph's transaction is already thread-safe for
  buffering, check commit). Add to "Using AmoebaGraph's property indexes" that `BigDecimal` values are not yet
  order-preserving (tag 9).
- [ ] **Step 2:** Read `docs/Design.md` against the spec and the code: every section filled, Conformance listing each
  opt-out with its reason.
- [ ] **Step 3:** Run `sbt test`. Expected: all suites pass.
- [ ] **Step 4: Manual run on a real Aspen system** (Aspen's UsageGuide: a local host with AmoebaGraph's jar loaded via
  `--load-jars`): `amoebagraph create g <pool>`; `sbt "run serve --client-config <cfg> g"`; from a Gremlin console or
  a Python `gremlinpython` client, `g.addV('p').property('name','a').iterate()` and `g.V().valueMap().toList()`.
  Also `AmoebaTinkerGraph.open(conf)` with the two keys from a scratch `sbt console`. Report what was run and seen.
- [ ] **Step 5:** Commit: `"Backlog, documents"`.
