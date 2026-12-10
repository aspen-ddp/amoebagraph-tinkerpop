# AmoebaGraph TinkerPop: Design

Date: 2026-12-10. Status: approved for planning.

## Intent

AmoebaGraph should be usable as a graph database through Apache TinkerPop. An operator starts an AmoebaGraph server for
a database, and applications written against the TinkerPop API (Gremlin, through any TinkerPop driver) use it. JVM
applications may instead open the database in their own process through the same API.

AmoebaGraph itself is a Scala 3 library on Aspen with a deliberately small API (`GraphDatabase`, `GraphTransaction`,
`GraphReads`) and no query language; its `docs/Design.md` says a TinkerPop frontend is to be a separate project. This is
that project, `amoebagraph-tinkerpop`, a sibling of `../amoebagraph`, in the way AmoebaFS is a sibling of Aspen: an
ordinary user of AmoebaGraph's published jar.

## Goals

1. **Embedded provider.** An implementation of TinkerPop's Structure API (`Graph`, `Vertex`, `Edge`, `VertexProperty`,
   `Property`, `Transaction`, `Graph.Features`) over an AmoebaGraph database, so a JVM application runs Gremlin
   traversals in-process. Built first.
2. **Server.** A command line program whose `serve <database-name>` command hosts the provider in Gremlin Server, so
   applications in any language with a TinkerPop driver connect remotely (`traversal().withRemote(...)`). Built second,
   on goal 1. It is modelled on `amoebafs serve` (`../amoebafs/src/main/scala/io/github/aspen_ddp/amoebafs/cmdline/Main.scala`).
3. **Conformance.** Pass TinkerPop's provider test suites (the structure suite and the Gherkin process feature tests in
   `gremlin-test`), with unsupported features declared unsupported through `Graph.Features`, never faked. Tests that
   still fail for reasons not worth fixing in this version (an assumed result order, scans too slow) may be opted out
   (`@OptOut`), each with its test name and a one-line reason. The list is kept in `docs/Design.md`, to shrink over
   time. Goal 3 is met when the suites pass with the declared features and that list.

## Non-goals (this version)

- **Property indexes.** Lookups by property value scan: a label's vertices through AmoebaGraph's label tree when the
  traversal names a label, otherwise every vertex. Indexes are AmoebaGraph backlog item "Property indexes"; using them
  here is this project's backlog item "Using AmoebaGraph's property indexes" (`Backlog.txt`).
- Multi-properties and meta-properties (AmoebaGraph has neither).
- `GraphComputer` (OLAP), graph variables, full-text or geo search.
- Groovy script evaluation in the server.
- Server authentication and TLS (backlog).
- Creating databases. `serve` and `open` load an existing database; `amoebagraph create` makes one. A typo in a name
  must fail, not serve an empty new database (as `amoebafs serve` does).

## Anti-goals

- **Faking TinkerPop semantics.** A feature that cannot be provided faithfully is declared unsupported. Example:
  multi-properties are not emulated with list values.
- **Reaching into AmoebaGraph's internals.** No code in a package under `io.github.aspen_ddp.amoebagraph` (in Scala, a
  subpackage sees the parent's `private[amoebagraph]`), and none under `io.github.aspen_ddp.aspen`. Anything missing
  becomes public API in AmoebaGraph (or Aspen) first. A boundary test enforces this, as AmoebaGraph's
  `AspenBoundarySuite` does for Aspen.
- **Weakening AmoebaGraph's guarantees.** One TinkerPop transaction commits as one AmoebaGraph transaction, so readers
  never see a partial change.

## Constraints

- Scala 3 (the version AmoebaGraph uses, 3.7.3), sbt, built against `amoebagraph` 0.1-SNAPSHOT and Aspen 0.6-SNAPSHOT
  from `sbt publishLocal`. Shared libraries (scribe, scopt, os-lib, scaffeine) come with Aspen, in its versions.
- Follow AmoebaGraph's development rules (its `CLAUDE.md`): quiet syntax, crash-only (no clean shutdown), Aspen's
  invariants for any Aspen use.
- Every `AspenClient` this project makes registers `GraphDatabase.typeFactories`. This project adds no Aspen types of
  its own, so Aspen hosts need only AmoebaGraph's jar loaded, not this one.
- TinkerPop 3.8.x (the line `../janusgraph` uses, 3.8.2).
- **Netty.** Aspen uses Netty 4.2.19. Gremlin Server and the TinkerPop driver bring their own Netty. Both must work in
  one process. Verify this first (a spike that starts Gremlin Server next to an Aspen client), before building on it.
  If the spike fails, in this order (my call): force Aspen's Netty 4.2 for the whole build (`dependencyOverrides`; 4.2
  keeps 4.1's API, so Gremlin Server may run on it); failing that, shade Gremlin Server's Netty into a relocated package
  with an assembly of the server program. Running the server in a separate class loader is the last resort.
- AmoebaGraph's API is asynchronous (`Future`); TinkerPop's Structure API is synchronous and iterator-based. The
  provider blocks on futures. It must never block on a thread of the Aspen client's own execution context
  (`client.clientContext`), or it deadlocks; document this for embedded users (do not call the TinkerPop API from a
  future callback on that context).
- AmoebaGraph changes are allowed where the provider needs public API that is missing (the anti-goals require it). They
  are made in AmoebaGraph first, with its own tests and `docs/Design.md`, then `sbt publishLocal`, before the step here
  that needs them. The test jar publish is the first such change, and the first step of the plan.

## Approaches considered

1. **Embedded provider only.** In-process, no extra hop, Aspen already distributes the data. JVM only, every
   application carries an Aspen client and the type registration.
2. **Gremlin Server hosting the provider** (`serve`). Any language, no Aspen in applications, remote transactions. An
   extra hop, Gremlin Server's dependencies alongside Aspen's, a server to run.
3. Rejected: a Gremlin wire protocol of our own (much work, no gain); a Cypher/Bolt frontend (not TinkerPop).

**Chosen:** both, the embedded provider first and `serve` as a thin layer on it, in a separate project
`../amoebagraph-tinkerpop`. Separate because AmoebaGraph's design keeps the query frontend out of the storage library,
and keeps Gremlin Server's dependencies out of it.

## Design

### Project

- `../amoebagraph-tinkerpop`, its own sbt project and git repository, laid out as AmoebaFS is: a `CLAUDE.md`, a
  `README.md`, `docs/Design.md` (kept current, as in AmoebaGraph), `docs/superpowers/specs/`, `Backlog.txt`.
- Package root `io.github.aspen_ddp.amoebagraph_tinkerpop` (my call: not a subpackage of `amoebagraph`, see Anti-goals).
- Dependencies: `amoebagraph` (compile; test fixtures, below), `gremlin-core`, `gremlin-server`, `gremlin-test` and a
  JUnit runner for sbt (test), `gremlin-driver` (test, for server tests).
- **AmoebaGraph change:** publish its test jar (`Test / publishArtifact := true`, as Aspen's build does) so this
  project's tests can use `GraphTestSuite` and, through it, Aspen's in-memory fixtures. Update AmoebaGraph's
  `docs/Design.md` "What it is" to name this project instead of "a separate project".

### Opening a graph

- `AmoebaTinkerGraph.open(db: GraphDatabase)`: for applications that already have an Aspen client and a loaded database.
- `AmoebaTinkerGraph.open(conf: Configuration)`: the static entry point TinkerPop's `GraphFactory` and Gremlin Server
  use (`gremlin.graph` naming the class). Configuration keys (names are the builder's): the Aspen client configuration
  file, the database name, optionally the network cache directory. It makes an Aspen client with
  `GraphDatabase.typeFactories` (through Aspen's `ClientSession.createAspenClient`, as AmoebaFS does; that toolkit is
  unstable, accepted) and loads the database, failing if it does not exist.
- One graph instance per database per process.

### Identifiers

AmoebaGraph ids are opaque bytes (`GraphId`), with a typed form `TypedId` (int, long, float, double, string, UUID).
TinkerPop applications pass ids as Java objects, and drivers may send an integral id as `Integer` or `Long`.

- Accepted user-supplied ids: integral numbers (`Byte`, `Short`, `Integer`, `Long`), all stored as `TypedId.LongId`, so
  `g.V(1)` and `g.V(1L)` find the same vertex; `String` as `StringId`; `UUID` as `UuidId`. Any other type is refused
  with TinkerPop's standard exception for unsupported id types. (Floating point ids are refused: equality is unreliable.)
- `element.id()` returns the decoded value: `Long`, `String` or `UUID`. The string `"1"` and the number `1` are
  different ids.
- Features: user-supplied ids on; numeric, string and UUID ids on; any-ids and custom-ids off. `willAllowId` accepts
  exactly the types above.
- Without a supplied id, the provider generates a random UUID (vertices and edges alike).
- A stored `GraphId` that does not decode as a `TypedId` (written through AmoebaGraph's API directly) must still be
  reachable and round-trip; how it is exposed is the builder's call (for example a small id wrapper type).
- Features: user-supplied ids supported (numeric, string, UUID); any-ids and custom-ids not.
- `VertexProperty.id()`: derived from vertex id and key (there is one property per key); its form is the builder's.

### Elements

My call, as TinkerGraph and other transactional providers do: a TinkerPop `Vertex` or `Edge` is a light handle, its id
and label (and an edge's endpoint ids), bound to the graph, not to a transaction. Every read through a handle
(`property`, `properties`, `edges`, `vertices`) and every write goes through the calling thread's current transaction,
opening one if none is open. So a handle held across a `commit()` or passed to another thread sees that thread's
transaction, its own writes and the committed state. A handle whose element is gone (removed in this transaction, or
committed as removed) fails reads with TinkerPop's element-not-found exception. Handles compare equal by id
(TinkerPop's `ElementHelper`).

- `VertexProperty`: one per key (cardinality single). Its `properties()` is empty and its `property(k, v)` fails
  TinkerPop's meta-properties-unsupported exception.
- `addEdge` to a vertex that does not exist (removed in this transaction, or not committed) fails at once, by a read
  in the transaction, rather than at commit as AmoebaGraph alone would.
- A self-loop comes twice from `bothE()`, once per end: AmoebaGraph and TinkerPop agree.
- After a vertex removal commits, its edges are gone for every reader at once, though a durable removal deletes their
  copies afterwards: AmoebaGraph's reads treat copies whose other end is in the removal register as absent (its
  `docs/Design.md`, "The removal register").

### Labels

One label per vertex and edge, as in TinkerPop 3.x. The default label (`vertex`, `edge`) when none is given.

### Property values

AmoebaGraph stores property values as bytes. This project defines their encoding, a persisted format documented in its
`docs/Design.md`:

- A leading format byte (version), then a type tag, then the payload.
- Types: `Boolean`, `Byte`, `Short`, `Integer`, `Long`, `Float`, `Double`, `BigInteger`, `BigDecimal`, `String`, `UUID`,
  `java.util.Date`, `java.time` types GraphBinary carries (`OffsetDateTime` at least), `byte[]`; and `List`, `Set`,
  `Map` of these. Any other type is refused with TinkerPop's exception for unsupported data types.
- **Canonical:** equal values of one type give equal bytes (normalise floating point as `TypedId` does).
- **Order-preserving within each scalar type:** unsigned byte order of the encoding is the value order, so a later
  property index can range over it. Collections need not be ordered. Whether numerics of different types (`1`, `1L`,
  `1.0`) compare equal in an index is settled with the index work; in-memory Gremlin comparison already handles it.
- `null` property values unsupported (feature declared off); setting a property to `null` is refused as TinkerPop
  specifies for providers without null support.
- Each `Features` data type flag (`supportsMapValues`, `supportsUniformListValues`, `supportsMixedListValues` and
  the rest) is declared exactly as the encoding supports it. Dates and times order by instant. The builder settles which
  `java.time` types beyond `OffsetDateTime` the suites need.
- Values not decoding in this format (written through AmoebaGraph's API directly) are exposed as `byte[]`.
- AmoebaGraph's size limits (key, value) surface as TinkerPop-appropriate exceptions with AmoebaGraph's message.

### Reads and iteration

- `graph.vertices(ids*)` / `edges(ids*)`: with ids, `getVertex`/`getEdge` each; without, a walk (`foreachVertex`,
  `foreachEdge`).
- `vertex.edges(direction, labels*)` and `vertex.vertices(...)`: `foreachEdge(vertexId, direction, labels)`.
- A provider strategy folds a leading `has(T.label, ...)` (and `hasLabel`) into the graph step so `g.V().hasLabel(x)`
  walks the label tree (`foreachVertexWithLabel`) rather than every vertex, modelled on TinkerGraph's
  `TinkerGraphStepStrategy`. Other `has()` steps filter as usual.
- Walks are push-based (`fn: A => Future[Unit]`, one element at a time). The provider bridges them to TinkerPop's
  iterators: the walk's `fn` completes when the consumer asks for the next element, so at most a small buffer is held.
  An iterator closed or abandoned early (`limit()`) ends the walk by failing its next `fn`. My call on threads: no pool
  of the provider's own. The walk runs on the Aspen client's context; its `fn` hands the element over and returns a
  future the consuming thread completes when it asks for the next one. The consumer (an application or Gremlin Server
  worker thread, never the client's context) blocks on the handover. The rest of the mechanism is the builder's.
- Properties are read lazily (`vertexProperty`, `vertexProperties`), not with every vertex.
- Walks are not isolated (AmoebaGraph's semantics); TinkerPop does not require isolation.

### Transactions

- `graph.tx()` is a thread-local transaction (TinkerPop's `AbstractThreadLocalTransaction` pattern) wrapping one
  `GraphTransaction`, opened automatically on first use. Reads and writes go through it, so a traversal sees its own
  writes. `commit()` calls `GraphTransaction.commit()`; `rollback()` discards it (nothing has been written to Aspen).
- **Read-only transactions do not commit.** A `GraphTransaction` with reads and no writes validates its read set at
  `commit()` and may fail `ReadConflict` (`GraphTransaction.commit`). A read-only traversal failing that way would
  surprise a TinkerPop application, and its reads gain nothing from validation. So `commit()` of a TinkerPop
  transaction with no buffered writes discards the `GraphTransaction` instead (my call). This also keeps read sets from
  growing across a long read-only session: every commit or rollback starts afresh.
- Threaded transactions (`tx().createThreadedTx()`) not supported in this version (feature declared off).
- AmoebaGraph checks some errors only at commit (an id already in use). Where TinkerPop's tests expect an immediate
  exception (adding a vertex with an existing id), the provider reads first in the transaction. The builder finds which
  checks the suites require.
- `ReadConflict` and `TooManyCollisions` surface from `commit()` as a TinkerPop transaction failure whose cause is
  AmoebaGraph's error, so an application can recognise it and rerun. No automatic rerun: a traversal may have side
  effects outside the graph. `CommitOutcomeUnknown` surfaces likewise, documented as "may have committed".
- Removing a vertex removes its edges (AmoebaGraph does). AmoebaGraph decides inline or durable removal itself.
- Persistence feature on. Graph `close()` releases the transaction state; it is not a shutdown of anything durable
  (crash-only).

### Server (`serve`)

- A program in this project (name is the builder's; `amoebagraph-tinkerpop`), built on Aspen's `CommandLineProgram`
  as `amoebagraph` and `amoebafs` are. Commands: `serve` (and `list`, as `amoebagraph list`, if cheap).
- `serve <database-name>` options: the Aspen client configuration and bootstrap host (Aspen's standard options), the
  network cache directory, `--host` (default `127.0.0.1`), `--port` (default `8182`, Gremlin Server's), the worker
  thread count.
- It loads the database (failing with a one-line error if absent, as `amoebafs serve` does), configures Gremlin Server
  in code (no YAML needed): one graph, traversal source `g`, GraphBinary serializer (and GraphSON if drivers need it),
  the non-Groovy traversal language engine only. It starts the server and blocks forever.
- **Blocking.** Every request blocks its worker thread on Aspen I/O. Size Gremlin Server's worker pool for that, as
  `amoebafs serve` runs 256 NFS workers (`NfsWorkerThreads`), and make it configurable.
- **Transactions:** sessionless requests commit at the end of each request (Gremlin Server's managed transactions).
  Remote `g.tx()` (sessions) works because a session's requests run on one thread, matching the thread-local
  transaction.
- **No authentication.** Listening on localhost by default is the protection; `--host` opens it to the network,
  documented as unauthenticated. Authentication and TLS go into this project's backlog.

### Testing

- TinkerPop's structure suite and process feature tests run against the provider, on Aspen's in-memory system (through
  AmoebaGraph's published test fixtures). Each test graph is a new database with a unique name; clearing a graph between
  tests is by new database, not deletion. Tests depending on unsupported features are skipped through `Features`, not
  by hand-maintained exclusions where TinkerPop offers `@OptOut`, which is used (with a reason) for anything else.
- Unit tests for the value encoding: round trip of every type, canonical bytes, order preservation within each scalar
  type.
- Server tests: start `serve` in-process on a free port against the in-memory system, connect with `gremlin-driver`,
  run traversals, sessionless and with `g.tx()`.
- The boundary test (Anti-goals).

## Left to the builder

Configuration key names; the id wrapper for non-`TypedId` ids; the exact value encoding layout; the walk-to-iterator
bridge; which immediate checks the suites demand; the program name; whether GraphSON is needed; how Gremlin Server is
configured in code and whether its Groovy dependency can be excluded; the test harness wiring (TinkerPop 3.8's suites
are JUnit 4 runners: `junit-interface` for sbt).

The project starts from nothing: `../amoebagraph-tinkerpop` holds only this document and `Backlog.txt`, and has no git
repository yet.

## Open work (into this project's Backlog.txt)

- Using AmoebaGraph's property indexes (written).
- Server authentication and TLS.
- Threaded transactions.
