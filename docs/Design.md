# AmoebaGraph TinkerPop Design

This document describes amoebagraph-tinkerpop as it is implemented: how it maps TinkerPop's graph model onto an
AmoebaGraph database, the trade-offs behind those choices, and what running it needs. It is kept up to date with the
code (see `CLAUDE.md`). The dated specs in `docs/superpowers/specs/` record how each part was decided; where they and
this document differ, this document and the code are current.

## What it is

amoebagraph-tinkerpop makes an AmoebaGraph database usable as a graph database through Apache TinkerPop (3.8).
AmoebaGraph is a Scala 3 graph library on Aspen, a distributed transactional object store, with a deliberately small
asynchronous API and no query language; this project is its TinkerPop frontend, kept separate so the storage library
carries neither a query language nor Gremlin Server's dependencies. It is an ordinary user of AmoebaGraph's published
jar.

It offers two ways in:

- **Embedded.** An implementation of TinkerPop's Structure API (`Graph`, `Vertex`, `Edge`, `VertexProperty`,
  `Property`, `Transaction`, `Graph.Features`) over an AmoebaGraph database, so a JVM application runs Gremlin
  traversals in its own process, as an Aspen client.
- **Server.** A command line program whose `serve <database-name>` command hosts the embedded provider in Gremlin
  Server, so applications in any language with a TinkerPop driver connect remotely.

Unsupported TinkerPop features are declared unsupported through `Graph.Features`, never emulated. One TinkerPop
transaction commits as one AmoebaGraph transaction, so readers never see a partial change. Databases are made with
AmoebaGraph's own `amoebagraph create`: this project opens and serves existing databases only, so a mistyped name fails
rather than serving an empty new database.

Not included (this version): multi-properties and meta-properties,
`GraphComputer`, graph variables, full-text or geo search, Groovy script evaluation and `io()` in the server, and
authorization in the server: every user who logs in reads and changes the whole database.

## Identifiers

`codec.IdCodec` maps TinkerPop ids (Java objects) to AmoebaGraph's `GraphId` and back.

- Accepted ids: `Byte`, `Short`, `Integer` and `Long` are all stored as `TypedId.LongId`, so `g.V(1)` and `g.V(1L)` find
  the same vertex; `String` as `StringId`; `UUID` as `UuidId`. An `Element` stands for its `id()`. Any other type,
  floating point numbers included (equality is unreliable), is refused, and `IdCodec.isSupported` says which.
- `element.id()` returns the decoded `Long`, `String` or `UUID`. The string `"1"` and the number `1` are different ids.
- A stored `GraphId` that is not a long, string or UUID `TypedId` (an `IntId`, `FloatId` or `DoubleId`, or bytes written
  through AmoebaGraph's API directly) is exposed as a `RawId` wrapping its bytes, printed as `raw:` and the hex bytes.
  Passing a `RawId` back as an id gives the same `GraphId`, so such vertices stay reachable, in-process only:
  GraphBinary has no type for a `RawId`, so a served graph cannot carry one (see "Server", "Ids over the wire").
- Without a supplied id, the provider generates a random UUID (`UuidId`), for vertices and edges alike.

## Property values

A property value is stored as AmoebaGraph's opaque bytes, written by `codec.ValueCodec`. This is a persisted format and
never changes incompatibly. Layout: byte 0 is the format version (1), byte 1 the tag, then the payload.

| Tag | Type | Payload |
|---|---|---|
| 1 | Boolean | one byte, 0 or 1 |
| 2 | Byte | one byte with the sign bit flipped |
| 3 | Short | 2 bytes big-endian, sign bit flipped |
| 4 | Integer | 4 bytes big-endian, sign bit flipped |
| 5 | Long | 8 bytes big-endian, sign bit flipped |
| 6 | Float | IEEE bits as 4 bytes big-endian; positive: sign bit flipped; negative: all bits inverted |
| 7 | Double | the same, 8 bytes |
| 8 | BigInteger | sign byte (0 negative, 1 zero, 2 positive), 4-byte big-endian magnitude length, magnitude (big-endian, no leading zero); for negatives the length and magnitude bytes are inverted |
| 9 | BigDecimal | after `stripTrailingZeros`: scale as 4-byte big-endian Int, then the unscaled value as tag 8's payload |
| 10 | String | UTF-8 |
| 11 | UUID | 16 bytes: each long big-endian with the sign bit flipped |
| 12 | java.util.Date | epoch millis as tag 5's payload |
| 13 | OffsetDateTime | epoch second as tag 5's payload, nano as 4 bytes big-endian, offset seconds as tag 4's payload |
| 14 | byte[] | the bytes |
| 20 | List | element count (4 bytes big-endian), then each element |
| 21 | Set | the same, elements sorted by their encoded bytes |
| 22 | Map | entry count, then each key and its value, entries sorted by the encoded key then value |

A collection element (and a map key or value) is a 4-byte big-endian length followed by a full nested encoding: tag and
payload, without the version byte. Collections nest. Float and Double are normalised as AmoebaGraph's `TypedId` does:
every NaN becomes the canonical NaN and -0.0 becomes 0.0. Equal values therefore always encode to equal bytes (a Set's
insertion order, a BigDecimal's trailing zeros and the NaN bit pattern do not matter). Every scalar encoding except
BigDecimal orders by unsigned byte comparison as the values order (OffsetDateTime orders by instant, then offset);
BigDecimal is canonical but not order-preserving (the scale comes first), which a later index design revisits
(`Backlog.txt`, "Using AmoebaGraph's property indexes").

Other types (including null, `Character` and arbitrary objects) are refused with TinkerPop's
`Property.Exceptions.dataTypeOfPropertyValueNotSupported`. Bytes that are not in this format (no version byte 1, an
unknown tag, or malformed) decode as their raw `byte[]`, so values written by other users of the database stay readable.
Decoded collections are `java.util` List, Set (insertion ordered) and Map. Scala `BigInt`, `BigDecimal`, `Seq`, `Set` and
`Map` are accepted on encode and decode as the `java.math` and `java.util` types. A Set drops elements that encode
equally (0.0 and -0.0, two NaNs); a Map whose keys encode equally is refused.
A String payload that is not well-formed UTF-8 decodes as the raw `byte[]`.
A subclass of `java.util.Date` (`java.sql.Timestamp`, `java.sql.Date`, `java.sql.Time`) is stored as tag 12, epoch
millis, and reads back as a plain `java.util.Date`: a `Timestamp`'s nanoseconds below the millisecond are lost
(`ValueCodecSuite`). An application needing them stores an `OffsetDateTime` (tag 13), which keeps nanoseconds.

## Elements and transactions

`AmoebaTinkerGraph.open(db)` makes a TinkerPop `Graph` over a database the application has loaded with its own Aspen
client (which registers `GraphDatabase.typeFactories`). Closing it rolls back the calling thread's transaction and
closes nothing else; nothing durable is shut down (crash-only). The constructor is private, so the companion, which
registers the provider's traversal strategies with TinkerPop, has always loaded before a graph exists.
`open(db, conf)` is the same with `conf` as the graph's `configuration()`, for an application's own factory that
`GraphFactory.open` reaches (the conformance suites' `AmoebaTestGraphs` is one).

**Handles.** A TinkerPop `Vertex` (`AmoebaVertex`) is a light handle, its id and label, bound to the graph and not to a
transaction. Every read and write through it goes through the calling thread's transaction, opened if none is. So a
handle kept across a `commit()`, or passed to another thread, sees that thread's transaction: its own writes over the
committed state. Handles compare equal, and hash, by id (`ElementHelper`), and print as TinkerPop's `StringFactory`
does (`v[1]`).

- A read through a handle whose vertex is gone (removed in this transaction, or committed as removed) fails an
  `IllegalStateException`, "Vertex with id … was removed.", as TinkerGraph's do (TinkerPop 3.8 has no
  `Element.Exceptions.elementAlreadyRemoved`): its properties, and the walks of its `edges` and `vertices`, whose
  `hasNext` throws it in place of AmoebaGraph's `VertexNotFound` (`VertexSuite`). A write through it is buffered as it
  is, unread: it fails the commit (`VertexNotFound`, as a `TransactionException`). Reading before every write would put
  the vertex in the read set, turning concurrent writes to its other properties into read conflicts.
- `addVertex` with a supplied id (`T.id`) reads the vertex in the transaction first and fails
  `Graph.Exceptions.vertexWithIdAlreadyExists` at once if there is one, as TinkerPop expects (AmoebaGraph alone fails
  only the commit, `IdAlreadyInUse`). The read joins the read set, so a racing creation fails the commit instead. An id
  of an unsupported type fails `Vertex.Exceptions.userSuppliedIdsOfThisTypeNotSupported`. Without an id, a random UUID.
  Without a label, `vertex`.
- `VertexProperty` (`AmoebaVertexProperty`): one per key, cardinality `single`; another cardinality fails
  `VertexProperty.Exceptions.multiPropertiesNotSupported`. It holds the value it had when read or set. It has no
  meta-properties: `properties()` is empty, and `property(k, v)` (or key-values given with a vertex property) fails
  `VertexProperty.Exceptions.metaPropertiesNotSupported`. Its id is the list `[vertex id, key]` (an `ArrayList`: Gryo
  registers it and not the JDK's immutable lists), unique and of types every TinkerPop serializer carries.
- Null values: TinkerPop 3.8 has no exception refusing them for a provider without null values. As its structure
  tests and TinkerGraph expect, a null value is no value: `addVertex("k", null)` sets no property `k`, and
  `property("k", null)` removes `k` and returns the empty property.
- AmoebaGraph's size limits (`IdTooLarge`, `LabelTooLarge`, `PropertyKeyTooLarge`, `PropertyValueTooLarge`), checked
  when a write is buffered, fail it at once as an `IllegalArgumentException` with AmoebaGraph's message and its error
  as the cause. A value of a type the encoding refuses fails `Property.Exceptions.dataTypeOfPropertyValueNotSupported`.
- `graph.vertices()` with no ids walks every vertex (`foreachVertex`) through a `WalkIterator`; with ids (values or
  vertices), it reads each (`getVertex`), in order, skipping absent ones and ids of unsupported types. Properties are
  read when asked for (`vertexProperty`, `vertexProperties`), not with the vertex.
- Ids passed to `graph.vertices(...)` and `graph.edges(...)` are all elements or all plain ids; a mixture fails an
  `IllegalArgumentException` (TinkerPop 3.8.2 has no `Graph.Exceptions.idArgsMustBeEitherIdOrElement`, so the provider
  makes its own).
- **Edges.** `AmoebaEdge` is a handle like the vertex's: the edge's id, label and end ids, as read, bound to the graph,
  with the same transaction rules. A read through an edge that is gone fails `IllegalStateException`, "Edge with id …
  was removed."; a write to it fails the commit (`EdgeNotFound`). `AmoebaProperty` is an edge's property (value as
  read or set; `property(k, null)` removes `k`).
- `addEdge` reads both end vertices in the transaction first and fails at once if either is absent (TinkerPop 3.8.2
  has no `Graph.Exceptions.elementNotFound`: a `NoSuchElementException`, "The Vertex with id … does not exist in the
  graph"). A supplied edge id in use fails `Graph.Exceptions.edgeWithIdAlreadyExists`; an unsupported id type fails
  `Edge.Exceptions.userSuppliedIdsOfThisTypeNotSupported`; without an id, a random UUID. Edge ids are apart from
  vertex ids. The label is required (`ElementHelper.validateLabel`).
- `vertex.edges(direction, labels...)` and `vertex.vertices(...)` walk the vertex's edge lists (`foreachEdge`) through
  a `WalkIterator`; a self-loop comes twice for `BOTH`. `graph.edges()` walks every edge, and with ids reads each.
  Removing a vertex removes its edges when it commits (AmoebaGraph's durable removal).
- `compute()` and `variables()` fail TinkerPop's not-supported exceptions.

**Transactions.** `graph.tx()` (`AmoebaTransaction`) is TinkerPop's thread-local transaction
(`AbstractThreadLocalTransaction`): each thread has at most one open `GraphTransaction`, opened on its first read or
write (TinkerPop's default read-write behaviour, `AUTO`) and ended by `commit()` or `rollback()`, after which the next
use opens a new one. A traversal therefore sees its own writes, and one TinkerPop transaction commits as one AmoebaGraph
transaction.

- **A commit without writes discards the transaction.** A `GraphTransaction` that only read validates its reads when
  committed and can fail `ReadConflict`; a read-only traversal failing that way would surprise a TinkerPop
  application, and its reads gain nothing from the validation. Every write through the provider marks the thread's
  transaction as writing; a commit of one that was not marked drops it. This also keeps read sets from growing over a
  long read-only session.
- A commit with writes waits for `GraphTransaction.commit()` (`Blocking`). Any failure is thrown as a TinkerPop
  `TransactionException` with AmoebaGraph's message and its error as the cause, so an application can recognise
  `ReadConflict` and `TooManyCollisions` (nothing committed: run the work again) and `CommitOutcomeUnknown` (it may
  have committed). There is no automatic rerun: a traversal may have had effects outside the graph. The transaction has
  ended either way.
- `rollback()` drops the transaction: nothing has been written to Aspen before the commit.
- Threaded transactions (`createThreadedTx`) are not supported: it fails TinkerPop's
  `threadedTransactionsNotSupported` (`Backlog.txt`, "Threaded transactions").
- **Blocking.** The Structure API is synchronous and AmoebaGraph's is asynchronous: every call blocks its thread on
  AmoebaGraph's futures. It must never be made on the Aspen client's execution context (`client.clientContext`), as
  from a callback of one of AmoebaGraph's futures: the work that would complete the future waits behind it.

### Features

`AmoebaFeatures` declares exactly what is supported:

- Graph: transactions and persistence on; concurrent access on (several graph instances over one database, in one
  process or many, as AmoebaGraph supports); threaded transactions, `GraphComputer` and variables off. I/O and
  orderability semantics are TinkerPop's defaults (on).
- Vertices: adding and removing vertices and properties on; multi-properties and meta-properties off; every key's
  cardinality is `single`. Null property values off.
- Ids, for vertices and edges: user-supplied, numeric, string and UUID ids on; custom and any ids off; `willAllowId` is
  `IdCodec.isSupported`. Vertex properties take no supplied ids (every id flag off).
- Edges: adding and removing edges and properties on; the same id flags.
- Property value types, for vertex and edge properties alike, as `ValueCodec` encodes them: boolean, byte, integer,
  long, float, double, string, byte array, map, uniform and mixed list values on; the other array types and
  serializable values off. (TinkerPop 3.8 has no `supportsCharValues`; `Character` is refused by the encoding.)

## Reads and walks

AmoebaGraph's walks are push-based (`fn: A => Future[Unit]`, one element at a time). `impl.WalkIterator` makes one a
TinkerPop `CloseableIterator`: the walk starts on the first `hasNext`, its `fn` hands the element over and returns a
future the consumer completes when it asks for the next one, so at most one element is held and no thread waits on the
walk's side. The walk runs on the Aspen client's context; the consumer (an application or Gremlin Server worker thread)
blocks on the handover. Closing the iterator, or dropping it (a cleaner closes it once unreachable), fails the walk's
pending `fn`, which ends the walk. An interrupt of the consumer waiting in `hasNext` closes the iterator too, and
throws TinkerPop's `TraversalInterruptedException` with the interrupt flag kept (see "Server", "Evaluation timeout").
Walks are not isolated (AmoebaGraph's semantics), which TinkerPop does not require.

- **An iterator that outlives its transaction's commit** (or rollback) walks on in the `GraphTransaction` it started
  in, not the thread's next one: it sees that transaction's own writes over the committed state, as it did before,
  and yields each element its transaction created once, committed or not; after a rollback it still yields the
  rolled-back writes, which no other read sees (`TransactionSuite`). Its elements are
  handles, so reads and writes through them go through the thread's current transaction. A commit does not close
  open iterators; a traversal closes its own when it ends. Tested on small graphs only: not a walk long enough to
  meet, in the committed state, an element its own transaction created and committed while the walk was under way.
- **A far vertex removed mid-walk.** `vertex.vertices(...)` reads the vertex's edge list when its walk starts, then
  reads each far vertex in the transaction as the consumer reaches it. A far vertex removed in between, by the walk's
  own transaction or committed by another, fails the walk at that element with the `NoSuchElementException` "The
  Vertex with id … does not exist in the graph" (`TransactionSuite`): it is not skipped. `edge.vertices(...)` reads its
  ends the same way and fails likewise. `vertex.edges(...)` yields the edges as read and does not read their far ends.

**Label walks.** `strategy.AmoebaGraphStepStrategy`, a provider optimization registered with TinkerPop's default
strategies for `AmoebaTinkerGraph` (in its companion), replaces each graph step (`g.V()`, `g.E()`) with a
`strategy.AmoebaGraphStep` and folds into it the `has` steps that follow (passing over no-op barriers; `hasId` becomes
the step's ids), modelled on TinkerGraph's `TinkerGraphStepStrategy` and `TinkerGraphStep`. The step's iterator:

- with ids, the elements of those ids (`graph.vertices(ids)`, `graph.edges(ids)`);
- else, if a folded container is on `T.label` with `eq` or `within` (`hasLabel(x)`, `hasLabel(x, y)`,
  `has(T.label, within(...))`), the label walks of its labels, one label after another
  (`foreachVertexWithLabel`, `foreachEdgeWithLabel`); the first such container chooses;
- else the full walk (`foreachVertex`, `foreachEdge`).

Every folded container still filters what the iterator yields, so the results are those of the traversal without the
strategy; only the walk changes. The label walks are the transaction's, as the full walks are: inside an open
transaction they include its uncommitted adds and leave out its uncommitted removes (`LabelWalkSuite`, against the same
traversal `withoutStrategies(AmoebaGraphStepStrategy)`). Other predicates on the label (`neq`, `without`, text
predicates) walk every element and filter, and so do property `has` steps unless a property index answers them
(next section). Unlike TinkerGraph's
step, which copies its matches into a list, the iterator is lazy over the walk: a traversal that stops early (`limit()`)
ends the walk when the traversal closes its steps, and the step closes its previous iterator when it supplies another or
is reset. A cloned step (`traversal.clone()`, even of a traversal under way) has its own containers and its own walk,
and never closes the original's.
Not applied on a `GraphComputer` (not supported).

## Property indexes

AmoebaGraph keeps declared property indexes, one per (element kind, label, key), exact in the same Aspen transaction
that changes the data. The graph step answers `has()` lookups from them. An index lookup does not change a result
(beyond the known divergences below): it only replaces a walk of a label's elements, or of every element, by a
lookup of the ones that can match.

**Probes and the superset rule.** `strategy.IndexProbe` turns the `has` containers folded into a graph step into
probes, one per property key (a key on `T.label`, `T.id`, `T.key` or `T.value` gets none). A probe is a list of parts,
each an exact stored value or a range of stored values in unsigned byte order. The rule: every value the key's
conditions accept lies in some part, and no stored value lies in two (overlapping parts are merged, an exact value
inside a range is dropped), so an element is never yielded twice. A probe may be wider than the conditions. The step
re-tests every folded container on what the lookup yields, so only the superset matters. A condition that cannot be
bounded safely gets no probe and is left to the filter. The conditions of one key (an `and`, or several `has` steps)
are intersected. A probe with no parts means nothing can match (`eq(NaN)`, `gt(5).lt(3)`), and no lookup is made.

The conditions served: `eq` and `within` (exact values or the ranges below), `gt`, `gte`, `lt`, `lte` (so `between` and
`inside`, which are `and`s of them), and `TextP.startingWith`. Anything else (`neq`, `without`, other text predicates,
a value of a type not listed) is not served. A probe is ranked by its kind: `eq` on a unique index, `eq`, a range with
both bounds, an open range. The fewest parts break a tie, then the order of the keys' first containers.

**Per type.**
- Strings, UUIDs, booleans and `Date` (not its subclasses): equality is one exact value. A string range is a range of
  UTF-8 encodings, ordered by code point, where Gremlin compares by `String.compareTo` (UTF-16 units). They agree on
  characters below U+D800, so a bound is cut at its first character at or above U+D800 and widened: the index may
  return more, never less, and the filter decides.
- Numbers: Gremlin compares numbers of different types in their common type (`NumberHelper.compare`): Long with Float
  or Double as doubles, anything with BigDecimal as BigDecimals. An index keys on the stored bytes of one type, so a
  numeric condition probes one part per stored type, found by binary search with `NumberHelper.compare` itself over
  that type's values. `eq(1)` accepts a stored `1L`, `1.0` and `1.0f`. Because a Long converts to a double with
  rounding, `eq(Long.MaxValue)` probes 5 parts. NaN is accepted by no condition. A BigInteger gets exact integer
  bounds, or its whole tag when a bound is too long to form. A BigDecimal's encoding is canonical but not ordered, so
  equality is exact and a range takes the whole tag. Only the numeric classes of `Byte` to `BigDecimal` are served.
- `OffsetDateTime`: Gremlin orders by instant, then local time, and the encoding by instant, then offset. A probe spans
  the instant's whole range of offsets, equality included.
- `startingWith(prefix)`: the range of the prefix's string encoding up to the prefix followed by `0xFF`, for a prefix
  without unpaired surrogates.

**Known divergences.** Otherwise a result with an index is the result without one.
- (a) `TextP.startingWith` on an indexed key is answered from the index as a range. A scan would throw
  `ClassCastException` when it meets a value of that key that is not a String. So with an index an error becomes an
  answer, but the answer is never different from what a scan returns where the scan returns one.
- (b) A traversal that writes, during its own iteration, to elements or keys its `has()` step reads may get a
  different result with an index than without one, but never duplicates. Each label's lookup, and each part's, sees
  the transaction's writes as they are when it starts, so a step naming no label sees elements of later labels that
  the traversal itself created (`g.V().has('status','new').addV('robot').property('status','new')` counts the new
  robots too, where the full walk does not), and an element moved into a range ahead of the walk is found by a label
  walk but missed by a lookup (TinkerGraph's index behaves the same). An element moved from one part of a probe into
  a later part is found again by the later part's lookup; the step remembers the ids a label's lookups yielded when
  its probe has several parts, and skips repeats (an element has one label, so labels cannot repeat each other).

**The key choice and planning.** A step plans per label, at run time (an index may be declared or dropped between runs;
`explain()` and `toString` are unchanged). The labels are those of the first `hasLabel`/`T.label` `eq`-or-`within`
container in the step, as in "Label walks".
For each, `strategy.IndexPlan.choose` takes the best-ranked probe whose key has a Ready index of the step's element
kind on that label, and the label's elements come from its lookups, one part after another. A label with no usable
probe is walked. Only Ready indexes are used: one Building would miss elements. The definitions are read
(`GraphDatabase.listIndexes`) only when the containers give some probe. If that read fails (any non-fatal error, such
as the upstream "index catalog has no generation", Backlog.txt), the step plans as if no index were Ready: it walks,
logs a warning naming the error, and its profile text says so (below).

Cost: `eq` on a number probes up to 8 parts, one per stored numeric type, and each part is its own lookup, so a
`within()` of N numbers is about 8N lookups.

With no label in the step, the labels are listed through AmoebaGraph's `foreachVertexLabel` and `foreachEdgeLabel`
(public for this use), filtered by the step's other containers on `T.label`, and each is planned as above. The listing
is made only when some probed key has a Ready index of the step's element kind; otherwise the step does the full walk,
as before. A label without an index is label-walked, so every element is reached once whatever mix of indexes there
is.

**Fallback.** If a label's lookup fails with `IndexNotFound`, `IndexNotReady` or `IndexedValueTooLarge` before it
yielded an element, the label is walked instead, and the profile says "fell back to label walk". If the index is gone
after elements were yielded, switching to the walk would repeat them, so the traversal throws
`IllegalStateException("The index on $label.$key was dropped during a lookup")`. Other errors propagate as walk errors
do. The iterator stays lazy, closes on `limit()` and reset, and clones as in "Reads and walks".

**Profile.** A profiled step carries the plan it ran as the annotation `amoebagraph` of its metrics: per label, either
`person: index email (eq, 2 parts)` (the kind is `eq`, `range` or `open-range`) or `person: label walk`, joined with
`; `, or `full walk`. A fallback adds `, fell back to label walk` to its label's text. When the index definitions
could not be read, the walk's text is prefixed `index definitions unreadable; `: `index definitions unreadable; full
walk`, or `index definitions unreadable; person: label walk; robot: label walk`.

**Errors.** `UniqueConstraintViolation` and `IndexedValueRefused` are `TransactionException`s in the root package,
each with the label and the key (AmoebaGraph's error, which does not name the element kind, is the cause).
- A commit refused because a unique index already holds the value throws `UniqueConstraintViolation`.
- A value over `db.config.indexedValueLimit` for a key with a Building or Ready index is refused at write time
  (`addVertex`, `addEdge`, `property`) with an `IllegalArgumentException`, as other size errors are; values within
  the limit cost no read. The commit stays authoritative (an index declared after the write was buffered): it throws
  `IndexedValueRefused`.
- `ReadConflict` and `CommitOutcomeUnknown` surface as before.

**Services.** `AmoebaTinkerGraph.getServiceRegistry` registers three start-only `g.call()` services, which work
embedded and over Gremlin Server (`g.call(...)` is gremlin-lang): `amoeba.index.declare(label, key, unique, element)`,
`amoeba.index.drop(label, key, element)` and `amoeba.index.list()`. `element` is `'vertex'` (default) or `'edge'`.
Each yields maps of `element`, `label`, `key`, `unique`, `state` (`Building`, `Ready` or `Failed`), `reason` (Failed
only) and `indexed` (Building only). `amoeba.index.declare` yields the index as listed right after the call (it may
already be Ready); `amoeba.index.drop` yields the index as listed just before the drop, and no row if it was not
listed then (never declared, or dropped concurrently). Each runs outside the calling thread's transaction. They reject parameter keys
they do not know, so a misspelled `unique` is an error, not a plain index. They are open to every connected client, as
the rest of the server is (no authorization): any user who can log in can declare or drop an index (Backlog.txt,
"Authorization of index management").

## Server

`server.GremlinService.start(graph, options, security)` runs Gremlin Server (3.8.2) in the calling JVM, configured in
code: no YAML file and no `graphs` entries. It starts the server, then puts the one graph into the server's
`GraphManager` as `graph` with its traversal source as `g`. The settings it sets:

- `host` (default `127.0.0.1`) and `port` (default `8182`, Gremlin Server's). Open (no `security`), there is no
  authentication or TLS: listening on loopback keeps out other hosts only, and every user and process of the host can
  connect. `serve` allows open only on loopback (below). Web pages are kept out by the `Origin` check below.
- TLS and authentication, with a `server.Security` (below): the TLS context and the users that logins are checked
  against.
- `Origin` check. Gremlin Server checks no WebSocket `Origin`, so any web page in a browser that reaches the server (a
  local one, for loopback) could open `ws://127.0.0.1:8182/gremlin` and read, change or delete the whole database, and
  a DNS-rebinding page the same through a name of the attacker's resolving to the server. The channelizer puts
  `server.OriginCheck` after Gremlin Server's HTTP aggregator, before the WebSocket handshake: an HTTP request whose
  `Origin` header is present and not the server's own is answered 403 Forbidden, with no upgrade, and the connection
  closed. Browsers always send `Origin` on a WebSocket handshake and a page cannot change it; other clients send none
  (gremlinpython's aiohttp) and pass, or their own connection's (the Java driver's Netty handshaker sends
  `http://<host>:<port>` of the URI it connected to, its host being `InetSocketAddress.getHostName` of the address
  given, so `Cluster.build("127.0.0.1")` sends `http://localhost:<port>`). An origin is the server's own when its
  scheme is `http`, `https`, `ws` or `wss`, it has no user, path (other than `/`), query or fragment, its port (given,
  or the scheme's default) is the server's port, and its host is `localhost`, an IPv4 loopback address (127.0.0.0/8),
  `::1`, the `--host` value (unless a wildcard, `0.0.0.0` or `::`), an address of one of the machine's network
  interfaces, or the machine's name as `InetAddress.getLocalHost` gives it, plain and canonical (found once, as the
  server starts: by the channelizer's `init`, on the starting thread, so a slow reverse lookup never stalls an event
  loop). An address of any interface is own even when the server listens on loopback only, so
  `http://<LAN address>:8182` passes: not an exposure, since a page with that origin needs a process listening on that
  address and port, which could connect to the server directly anyway. Addresses compare in their standard form, names
  case-insensitively and as written: never resolved, since resolving is what DNS rebinding exploits. Otherwise a page
  with such an origin would have to be served by this server, which serves none. The rule is the same whatever
  `--host` is. Refused: a Java driver whose `Origin` names the machine otherwise. It connects by name even when given an
  address: `Cluster.addContactPoint` makes it an `InetAddress` and `Host.makeUriFromAddress` takes
  `InetSocketAddress.getHostName`, which reverse-resolves it, so the `Origin` carries the address's PTR name. That
  passes only when the PTR name is the machine's own (canonical) name or there is no PTR record (the address itself is
  then sent); a DNS alias or another PTR name is refused. Through a forwarded port (Docker's `-p 9000:8182`) the
  `Origin`'s port is not the server's, and there is no workaround. The escape hatch for these cases would be an option
  naming more allowed origins (`serve --allow-origin`, `Backlog.txt`).
  `GremlinServiceSuite`: raw handshakes with a foreign, rebinding, `null`, other-port or malformed `Origin` (403), with
  none or the server's own (101), and the Java driver end to end.
- `gremlinPool`, the worker pool (default 256). Every request blocks its worker on Aspen I/O, so the pool is sized as
  `amoebafs serve` sizes its NFS workers, not by the processor count.
- `evaluationTimeout` (default 10 minutes, Gremlin Server's is 30 seconds), the longest a request may run.
- Serializers: GraphBinary (`GraphBinaryMessageSerializerV1`) only, which the Java driver uses by default.
- Script engines: `gremlin-lang` only, in place of the default `gremlin-groovy`. It parses Gremlin as a language and
  runs no arbitrary code. Groovy scripts and lambdas are refused by the channelizer, and `io()` by the traversal
  source (below).
  Naming only `gremlin-lang` does not keep Groovy out: Gremlin Server's script engine manager finds `gremlin-groovy`
  on the class path (below) and evaluates with it a script of that language, a script of no language (Gremlin
  Server's default is `gremlin-groovy`), and the lambdas of a traversal; each runs arbitrary code in the server. So
  the server's channelizer is `server.GremlinLangOnlyChannelizer`, Gremlin Server's WebSocket channelizer with
  `OriginCheck` (above) and a handler (`GremlinLangOnly`) before the op processors, which answers
  `REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS` (499) to an `eval` (a script, sessionless or in a session) whose language
  is not `gremlin-lang`, and to a `bytecode` request (a traversal) holding a lambda. A driver's traversals without
  lambdas, and `gremlin-lang` scripts, are evaluated; a `gremlin-lang` script names its traversal source with the
  alias `g` (the Java driver's `RequestOptions.addAlias("g", "g")`) (`ServeSuite`).

- Traversal source: `server.ServedTraversalSource`, the graph's own (its strategies, `AmoebaGraphStepStrategy`
  included) except that `io(file)` throws `UnsupportedOperationException` ("io() is not served: ..."). `io()` reads or
  writes a file at any path the client names, as the server's user: GraphML, GraphSON or Gryo, so it could overwrite
  any file the user may write, or load any such file into the database. Both ways in reach `io()` through this source:
  a traversal's bytecode is replayed on it, and a `gremlin-lang` script's `g` is it (`GremlinLangScriptEngine` takes
  only a `TraversalSource` binding; the graph bound as `graph` is not one). The refusal is in the source's class, not a
  strategy, so no request undoes it: `withoutStrategies`, `withStrategies` and the other source methods return a clone,
  which `Object.clone` keeps of this class (`ServeSuite`: write and read, over bytecode and `gremlin-lang`, with and
  without `withoutStrategies`; the file is not created). In-process, `graph.traversal().io(...)` works as TinkerPop
  defines it. What a request can still do is what Gremlin's steps do to the graph: read and change every element.

Gremlin Server's Groovy cannot be left out of the dependencies, though it is never configured: excluding
`gremlin-groovy` fails at start (`ServerGremlinExecutor` holds a `groovy.engine.GremlinExecutor`), and excluding
Groovy itself (`org.apache.groovy`) fails too (`GremlinExecutor` loads `GroovyScriptEngineImpl`).

**Secured: TLS and authentication.** The server is open or secured, never one of the two alone: a password never
crosses an unencrypted connection, and a non-loopback server is never open. The users are AmoebaGraph's, stored in the
database's root (`GraphDatabase.putUser`, `removeUser`, `users`; the `amoebagraph add-user`, `remove-user` and
`list-users` commands); every user who logs in has full read and write access.

- TLS (`server.ServerTls`). `ServerTls.load(setting, host)` turns a `TlsSetting` into a `LoadedTls`: a Netty
  `SslContext` (TLS 1.2 and 1.3 only), handed to Gremlin Server with `SslSettings.overrideSslContext` (its own key
  store setting reads JKS or PKCS#12 only, not PEM), the leaf certificate and, for a generated one, its `cert.pem`.
  `Files(cert, key)` reads a PEM chain, leaf first, and a PKCS#8 PEM key, RSA or EC, unencrypted: Let's Encrypt's
  `fullchain.pem` and `privkey.pem` as they are. A file missing or unreadable, or a key that does not match the
  certificate (a signature made with it does not verify with the certificate's key), is a `TlsError`, one line naming
  the file. Both are read once, at start: **a renewed certificate takes effect on restart**, which suits a crash-only
  program and certbot's `--deploy-hook` restarting `serve`.
- Self-signed certificates (`server.SelfSigned`, `TlsSetting.Directory(dir, extraNames)`). When `dir` holds neither
  `cert.pem` nor `key.pem`, it is created (mode 0700) and an EC P-256 key and a certificate are generated: subject
  `CN=AmoebaGraph Gremlin Server`, valid 10 years (from an hour back, for clock skew), `CA:false`, `serverAuth`, and as
  subject alternative names `localhost`, `127.0.0.1`, `::1`, the `--host` value unless a wildcard, the machine's name
  (plain and canonical), every address of its network interfaces, and every extra name (a name or an address). The
  certificate is built and signed first; then `key.pem` (0600) is written with Aspen's `SecretFile`, `createNew`; then
  `cert.pem` (0644) is written beside it under a temporary name and moved into place atomically. Two processes
  generating at once in one directory end up with one pair: only the process whose `createNew` of `key.pem` wins
  writes `cert.pem`, and the other waits for it (up to 5 seconds) and reads the winner's. Only an I/O failure or a
  crash between the two writes leaves `key.pem` alone. Later starts use the files as they are: a changed `--host` or
  `--tls-name` does not regenerate them; deleting them does. A directory holding one of the two only, a `dir` that is
  a file, and a write that fails (a directory that cannot be written) are `TlsError`s.
- Authentication (`server.AmoebaAuthenticator`). Gremlin Server's `authentication.authenticator`, given its
  `UserRefresh` through `authentication.config` (an in-code map: no static state). It answers SASL PLAIN, the only
  mechanism `WebSocketChannelizer`'s `SaslAuthenticationHandler` uses, with an `AuthenticatedUser` of the name. A
  wrong password and an unknown name fail alike (`UNAUTHORIZED`, "Username and/or password are incorrect"), logged at
  info with the remote address and the name (control characters escaped, cut to 256 characters). A client sending no
  credentials is answered with an `AUTHENTICATE` challenge it must answer: the Java driver, holding none, fails the
  request itself (`FORBIDDEN`). Nothing a client sends before it has logged in is run (`AuthenticationSuite`).
- The authentication thread pool. `SaslAuthenticationHandler` calls the authenticator from `channelRead`, and a
  check hashes the password with the full 600 000 PBKDF2-HMAC-SHA256 iterations AmoebaGraph stores: about 95 ms per
  check, measured on a 12th Gen Intel Core i9-12900K (5 `UserSnapshot.check` calls of a correct password timed after
  a warm-up, three rounds: 94, 95 and 99 ms). On a Netty event loop that would stall the I/O of every connection of
  the loop, so `GremlinLangOnlyChannelizer` re-adds the handler at its place in each channel's pipeline on
  `AuthExecutors`, a `DefaultEventExecutorGroup` of 4 daemon threads named `amoebagraph-auth`, shared by every server
  of the JVM: at most 4 logins hash at once, about 40 a second. The handler is `@Sharable`, its state in channel
  attributes. Every inbound message of a channel reaches it on one auth thread, in order, so requests deferred during
  a login keep their order among themselves. One consequence of the move: when a login succeeds, the handler, on the
  auth thread, removes itself from the pipeline and then hands the login's first request and the deferred ones to the
  next handler, which runs on the event loop, as tasks queued there. A request the event loop decodes after the
  removal and before it runs those tasks goes straight to the next handler, ahead of them (one that reached the
  handler before the removal is passed on behind them, from the same auth thread). Only a client that sends a request
  after its login response, before the login is answered, can see this; in a session, which runs its requests in
  the order they arrive, that request could run before the earlier ones. Sessionless requests have no order anyway.
  In Gremlin Server's own pipeline the handler runs on the event loop, and the removal and the hand-on happen in one
  step, with no such gap.
- The users (`server.UserRefresh`). The authenticator never reads Aspen: it checks against `UserRefresh.current`, an
  immutable `UserSnapshot` hashed and compared in memory. The first snapshot is the one `serve` reads before
  listening; it is then reloaded every 10 seconds (`GremlinService.Options.userRefresh`) on a daemon thread of its
  own, `amoebagraph-user-refresh`, never the Aspen client's context. A user added or removed takes effect within about
  10 seconds. A load that fails, or takes longer than the interval, keeps the last snapshot and logs a warning, so an
  Aspen outage neither locks everyone out nor cuts a removal short for longer than it lasts. A refresh finding no users
  keeps the server serving, with no one able to log in. A connection already logged in stays so: removing its user
  does not cut it (`AuthenticationSuite`).

The `Origin` check is the same in both modes: secured, it is defence in depth, since a page cannot log in without a
password.

**The `serve` command.** `cmdline.Main` is the `amoebagraph-gremlin` program, on Aspen's `CommandLineProgram` as
`amoebagraph` and `amoebafs` are. `serve [options] <database-name>`, finding the client config through `CommandLineProgram.clientArgs` like every Aspen program,, modelled on `amoebafs serve`:

| Option | Default | |
|---|---|---|
| `--bootstrap-host <host[:port]>` | the cached hosts | Aspen's standard option |
| `--network-cache-dir <dir>` | none | the Aspen network's cache across restarts; not shared by two processes |
| `--host <address>` | `127.0.0.1` | any but a loopback address needs TLS |
| `--port <port>` | `8182` | 1 to 65535 |
| `--workers <count>` | `256` | Gremlin Server's `gremlinPool`, at least 1 |
| `--evaluation-timeout <duration>` | `10m` | positive, such as `30s` |
| `--tls-cert <file>` | none | PEM certificate chain, leaf first; needs `--tls-key` |
| `--tls-key <file>` | none | its PEM private key (PKCS#8, RSA or EC, unencrypted); needs `--tls-cert` |
| `--tls-dir <dir>` | none | the self-signed certificate's directory; excludes `--tls-cert` and `--tls-key` |
| `--tls-name <name>` | none | repeatable: an extra DNS name or IP address for a certificate generated in `--tls-dir` |

The TLS options set `GremlinService.Options.tls` (`TlsSetting`: `Off`, `Files` or `Directory`). The parser
(`Main.checkArgs`) refuses, as usage errors: `--tls-cert needs --tls-key`, `--tls-key needs --tls-cert`, `--tls-dir
excludes --tls-cert and --tls-key`, `--tls-name needs --tls-dir`, and, with no TLS, `--host <h> is not a loopback
address: give --tls-cert and --tls-key, or --tls-dir`. Loopback (`Main.isLoopback`) is the name `localhost` in any
case, an IPv4 literal in 127.0.0.0/8, or an IPv6 literal equal to `::1` in any spelling (Netty's `NetUtil` parses
them). Nothing is resolved: any other name, and the wildcards `0.0.0.0` and `::`, are not loopback.

It makes an Aspen client registering `GraphDatabase.typeFactories`, loads the database (waiting at most 10 seconds;
an absent one prints `Error: database '<name>' not found`, and one not loaded in time `Error: database '<name>' did
not load within 10 seconds`, and exits 1; it never creates one), and reads its users (within the same 10 seconds).
Then, by mode:

- Open (no TLS option): the database must have no users. One with users is protected, even on loopback: `Error:
  database '<name>' has users; give --tls-dir, or --tls-cert and --tls-key`, exit 1. Adding a user to a database
  already served open takes effect at the server's next start.
- Secured (`--tls-cert` and `--tls-key`, or `--tls-dir`), the same on loopback as elsewhere: the database must have
  users, or no one could log in: `Error: database '<name>' has no users; add one with amoebagraph add-user`, exit 1
  (checked before any certificate is generated). A TLS setting that cannot be used prints `Error: TLS: <the
  TlsError's message>` and exits 1.

It then starts `GremlinService` on `AmoebaTinkerGraph.open(db)`, secured with `Security(tls, UserRefresh)` and the
refresh started, prints its announcement (`Main.announcement`), and blocks the main thread forever (crash-only: it is
stopped by killing it). Open: `AmoebaGraph Gremlin Server listening on <host>:<port>, database <name>`. Secured:
`AmoebaGraph Gremlin Server listening on <host>:<port> (TLS), database <name>`, then `Certificate SHA-256 fingerprint:
<fp>` (the leaf's DER encoding, uppercase hex pairs joined by `:`) and, for a generated certificate, `Self-signed
certificate: <path of cert.pem>`, so a client can verify, pin or trust it. A server that cannot start (a port in use)
prints a one-line error and exits 1. `list` lists the databases, as `amoebagraph list` does.
`Main.startServing(client, name, options)` is everything of `serve` after the client is made, which the tests run
against the in-memory Aspen.

**The launcher.** `amoebagraph-gremlin`, a bash script at the root of the checkout, runs `cmdline.Main` without
paying for an sbt start on every run, modelled on AmoebaFS's `amoebafs`. It finds the checkout through any chain of
symlinks to it, caches sbt's `runtime:fullClasspath` in `target/amoebagraph-gremlin-classpath`, and asks sbt again when
the cache is missing, a build file (`build.sbt`, `project/build.properties`, `project/plugins.sbt`) is newer, the
classes directory is gone (`sbt clean`), or the Aspen or AmoebaGraph jar is missing or newer than the cache (`sbt
publishLocal`, which may change their dependencies). A failed export leaves the cache as it was. It compiles nothing,
unless `ASPEN_COMPILE=1`. It runs `java` (`JAVA_HOME`'s, else the `PATH`'s) in the directory it was invoked from, so
relative paths are the caller's, with the flags of "Operational requirements", choosing them by that `java`'s version,
and exits with the program's status. `sbt run` remains, forking a JVM with the same flags.

**Server limits.** A renewed certificate takes effect on restart: there is no reload. There is no authorization: every
user has full access. Users are per database. Logins hash on 4 threads, about 40 a second.

**Transactions over the wire.** A sessionless request runs on one worker thread, and Gremlin Server commits the graph's
transaction when it succeeds and rolls it back when it fails: one request, one AmoebaGraph transaction. A remote
`g.tx()` is a session, whose requests all run on one thread, so the thread-local transaction spans them until its
`commit()` or `rollback()`. A failing request (a property value the encoding refuses, a commit's `ReadConflict`) fails
that request only: its transaction is rolled back and the server keeps serving.

**Evaluation timeout.** Gremlin Server's timer interrupts the worker of a request that runs past
`--evaluation-timeout`. The timer answers the client itself only when the worker has not started the request; a worker
marks the request started (`setStartedResponse`) before anything else, so once it runs, the answer is whatever the
worker's evaluation throws, and there is no race between the two. A worker blocked on AmoebaGraph gives up at once:
`Blocking.await` turns the `InterruptedException` into TinkerPop's `TraversalInterruptedException`, setting the
thread's interrupt flag again, and a `WalkIterator` waiting in `hasNext` closes itself first, so its walk ends at its
next element. An interrupted read or walk throws that `TraversalInterruptedException`, which Gremlin Server answers
with its timeout error (`SERVER_ERROR_TIMEOUT`, 598, "A timeout occurred during traversal evaluation ..."). An
interrupted commit throws a `TransactionException` instead (below), which it answers `SERVER_ERROR` (500). The worker
is then free for the next request. The futures waited on are not cancelled: a read finishes unread, and a commit runs
on.

**Commits of unknown outcome.** What a client sees when it cannot know whether its change committed:

- An evaluation timeout shorter than the commit's wait interrupts it. The commit fails a `TransactionException`
  ("The wait for the commit was interrupted; it may have committed") whose cause is the
  `TraversalInterruptedException`, embedded and served alike. Served, a sessionless request then fails with
  `SERVER_ERROR` (500) and that message, not the timeout error (`ServeSuite`, with the commit's messages held back by
  the test network). The commit runs on and may succeed.
- AmoebaGraph gives up waiting on a commit after 2 minutes with `CommitOutcomeUnknown`, which `Blocking`'s 5 minute
  wait lets through. It takes the same path, a `TransactionException` from the commit with AmoebaGraph's message, so a
  served request fails as above with that message (by that path; not tested with a real two minute wait). The change
  may have committed.

Either way the client finds out by reading: there is no automatic rerun, and a rerun of a change that did commit may
fail (an id already in use) or apply twice.

**Ids over the wire.** GraphBinary carries `Long`, `Integer`, `String` and `UUID` ids, so every id type the design
supports travels both ways; an `Integer` id finds the `Long` it is stored as (`g.V(1)`), and the string `"1"` does not.
A `RawId` (an id this project did not encode) is not a GraphBinary type: such elements are reachable in-process only,
through the embedded API.

## Conformance

TinkerPop's structure suite (`StructureStandardSuite`, from `gremlin-test` 3.8.2) runs against the provider as
`conformance.AmoebaStructureStandardTest`, a JUnit 4 test run through `junit-interface`; `AmoebaTinkerGraph` opts in
(`@Graph.OptIn(SUITE_STRUCTURE_STANDARD)`). The suite runs with the declared `Features` and the opt-outs below, and
nothing else is excluded: tests needing a feature declared off are skipped by TinkerPop itself.

`conformance.AmoebaGraphProvider`, modelled on TinkerGraph's `TinkerGraphProvider`, gives the suite its graphs. Each
is a database of the test JVM's one in-memory Aspen (`BlockingAspen.shared`), named in the graph's configuration by
the graph's name, test class and test method. Opening a configuration whose database is not known creates a new one;
`clear` forgets it, so the next graph of those names is a new, empty database. Nothing is ever deleted, and a test
that closes its graph and opens one again from the same names (`shouldPersistDataOnClose`) finds its data. The
configuration's `gremlin.graph` is `AmoebaTestGraphs`, whose static `open(Configuration)` (`GraphFactory.open`)
returns `AmoebaTinkerGraph.open(db, conf)`, so tests that open graphs through `GraphFactory` get the same graphs.
`convertId` gives the suite's ids as `Long`, as TinkerGraph's `LONG` id manager does.

Running it needs, in the test JVM, the `--add-opens` TinkerPop's own build gives its tests on JDK 17 and later
(`build.sbt`): Gryo's Kryo, which loads the suites' data, reflects into the JDK's classes. One run of the suite takes
about 8 minutes (1254 tests, every one a new database).

**Opt-outs.** Every opt-out is an `@Graph.OptOut` on `AmoebaTinkerGraph`, with its reason. All of today's need a
design decision, and are recorded as such: TinkerPop's tests expect an id to be found by another form of itself,
where this provider keeps an id's type (Identifiers). TinkerGraph meets them by choosing its id manager per test
(`TinkerGraphProvider.selectIdMakerFromTest`); one AmoebaGraph database declares numeric, string and UUID ids at once,
and `"1"` and `1` are different ids.

| Test | Methods | Reason |
|---|---|---|
| `GraphTest` | `shouldIterate{Vertices,Edges}WithNumericIdSupportUsing{String,Float,Double}Representation(s)` (12) | needs design decision: a numeric id is not found by its string or floating point form (an id keeps its type) |
| `GraphTest` | `shouldIterate{Vertices,Edges}WithUuidIdSupportUsingStringRepresentation(s)` (4) | needs design decision: a UUID id is not found by its string form (an id keeps its type) |
| `io.IoEdgeTest`, `[graphson-v1]` and `[graphson-v2]` | `shouldReadWriteEdge`, `shouldReadWriteDetachedEdge`, `shouldReadWriteDetachedEdgeAsReference` | needs design decision: the test looks an element up by `id().toString()`; a UUID id is not found by its string form |
| `io.IoVertexTest`, `[graphson-v1]` and `[graphson-v2]` | `shouldReadWriteVertexNoEdges`, `shouldReadWriteDetachedVertexNoEdges`, `shouldReadWriteDetachedVertexAsReferenceNoEdges`, `shouldReadWriteVertexWith{OUT,IN,BOTH}Edges` | the same |
| `io.IoGraphTest`, `[gryo-v3]` (both Gryo versions) | `shouldReadWrite{Modern,Classic}`, `shouldReadWrite{Modern,Classic}ToFileWithHelpers`, `shouldMigrate{Modern,Classic}Graph` | needs design decision: integral ids are stored as Long, so the toy graphs' Integer ids read back as Long |

**Process feature tests.** TinkerPop's Gherkin feature files (`gremlin-test` 3.8.2's
`org/apache/tinkerpop/gremlin/test/features`) run against the provider as `conformance.AmoebaFeatureTest`, modelled on
TinkerGraph's `TinkerGraphFeatureTest`: Cucumber's JUnit 4 runner (`cucumber-junit`, which `gremlin-test` brings; run
through `junit-interface`), with TinkerPop's step definitions (`org.apache.tinkerpop.gremlin.features`) and its Guice
object factory (`AbstractGuiceFactory`, registered for Cucumber in
`src/test/resources/META-INF/services/io.cucumber.core.backend.ObjectFactory`). Guice is the one dependency added
(`guice` 4.2.3, TinkerPop's version; `gremlin-test` leaves it to the provider).

`conformance.AmoebaWorld` (TinkerGraph's `TinkerWorld`) gives the scenarios their graphs: each toy graph (modern,
classic, crew, grateful, sink) is a database of `BlockingAspen.shared`, loaded once per JVM through
`AmoebaGraphProvider.load` and only read by the scenarios; the empty graph is a new database per scenario. It writes
an id into a script as the grammar reads it back: a `Long` as `1L`, a `String` quoted, a `UUID` as `UUID("…")`.
`g.io("data/…")` files are `gremlin-test`'s resources (Gryo and GraphSON as their v3 files), copied under
`target` as the provider's loader copies its files. After each scenario it rolls back the thread's
transactions. No value type was added for them: the `java.time` scenarios need only `OffsetDateTime`.

Tags left out, as features declared off or not TinkerPop's: `@GraphComputerOnly`, `@MultiProperties`,
`@MetaProperties`, `@AllowNullPropertyValues`, `@UserSuppliedVertexPropertyIds`, `@RemoteOnly`, and
`@TinkerServiceRegistry` (TinkerGraph's own `call()` services). Scenarios skipped, in `AmoebaWorld.Skipped`:

| Scenario | Reason |
|---|---|
| `g_addV_propertyXid_1X` (AddVertex) | needs design decision: looks the vertex of id 1 up by the string `"1"` (an id keeps its type) |
| `g_V_playlist_paths` (Paths, `@InsertionOrderingRequired`) | assumes TinkerGraph's insertion order of edges: the seeded shuffle then picks another path |
| `g_VX1_2_3X_repeatXboth_barrierX_emit_timesX2X_path` (Repeat, `@InsertionOrderingRequired`) | assumes TinkerGraph's insertion order of edges (an ordered result) |

The other `@InsertionOrderingRequired` scenarios pass. TinkerPop's step definitions skip a few scenarios of their own
(Gherkin cannot express them). One run of the feature tests takes about 5 minutes.

**Process feature tests with indexes.** `conformance.AmoebaIndexedFeatureTest` runs the same scenarios, tags and skips
again through `conformance.AmoebaIndexedWorld`, which declares a non-unique index on every (label, key) the toy graphs
hold, and on the keys the feature files write into the empty graph, and waits for them to be Ready. No result may
depend on whether an index exists. It counts index lookups and fails if none ran, so it cannot pass by never using
them. It is opt-in: it runs only with `AMOEBA_INDEXED_FEATURES` set,
`AMOEBA_INDEXED_FEATURES=1 sbt 'testOnly *AmoebaIndexedFeatureTest'`, and is skipped otherwise. Two upstream bugs it
exposed keep it off by default (Backlog.txt): rarely (about 1 in 400 setups of 24 indexes) `listIndexes` fails "the
index catalog has no generation", and in the full `sbt test` a transaction of the shared `TestNetwork` never settled,
so every later new database timed out. Both are expected to be in Aspen, and it becomes a default test once fixed.

## Operational requirements

**Index builds need AmoebaGraph's jar on the hosts.** Declaring an index starts a background build, an Aspen system
durable task of AmoebaGraph's, run by the hosts as its other tasks are (vertex cleanup). Hosts need AmoebaGraph's jar
loaded, as before; this project's jar is still not needed on them. Until the build ends the index is Building and is
not used.

**Mixin forwarders.** The build compiles with `-Xmixin-force-forwarders:false`, and must keep it. By default Scala 3
gives a class a forwarder for every Java default method it inherits, and with it lists the default's interface
(`Property`, `Element`) among the class's interfaces, before the one it extends. Jackson chooses a GraphSON serializer
by the first interface it knows, so `AmoebaVertexProperty` was written as a plain `Property`: no id and no label.
`ElementInterfacesSuite` pins it: each element class lists exactly its one TinkerPop interface, and a vertex property
round trips through GraphSON v3 with its id and label.

**Netty.** Aspen uses Netty 4.2.19; Gremlin Server 3.8.2 and its driver bring Netty 4.1.137 (through `netty-all`).
`build.sbt` forces every Netty module to Aspen's version (`nettyVersion`, in `dependencyOverrides`), `netty-all`
included, so the class path holds one Netty, 4.2.19, with no class in two jars (left alone, 4.1's `netty-codec` would
repeat classes of 4.2's `netty-codec-base`, and which copy loaded would depend on the class path's order). Gremlin
Server runs on 4.2, which keeps 4.1's API, beside an Aspen client in one JVM (`GremlinServiceSuite`), with no shading or
separate class loader. `netty-all` 4.2 also brings modules 4.1's did not (HTTP/3, QUIC, io_uring, marshalling,
protobuf codecs); nothing else on the class path changes. A Netty module added to the build later goes into the
override list too.

**An application's build repeats the overrides.** `dependencyOverrides` is not published in the POM, so an
application depending on this jar resolves Gremlin Server's own versions: Netty 4.1 jars mixed with Aspen's 4.2. Its
build must force Netty 4.2.19 for every module in `build.sbt`'s list; README, "Embedded use", has the sbt lines to
copy.

**Opening from a configuration.** `GraphFactory.open(conf)` with `gremlin.graph` set to
`io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph` reaches the companion's `open(Configuration)` (Scala's
static forwarder). Keys: `amoebagraph.client-config`, the path of the Aspen client configuration file (required);
`amoebagraph.database`, the database's name (required); `amoebagraph.network-cache-dir`, a directory for the Aspen
network's cache (optional). A missing required key fails with an `IllegalArgumentException` naming it, before any I/O;
an absent database fails `IllegalArgumentException("No AmoebaGraph database named '<name>'")`. The graph makes its own
Aspen client, registering `GraphDatabase.typeFactories`, and `close()` shuts that client and its network down. A
failure after the client is made (starting its network's I/O thread, or loading the database) shuts both down before
it is thrown; one inside `ClientSession.createAspenClient` leaves nothing for `open` to shut down (no test: neither
step can be made to fail against the in-memory Aspen).

**SnakeYAML.** Aspen and `gremlin-core` both use SnakeYAML 2.0, so no override is needed. Aspen reads every YAML
file with `SafeConstructor(LoaderOptions)`, the 2.x API; a TinkerPop upgrade that moved to another SnakeYAML major
would break client configuration loading (`serve`, `open(conf)` and `list`) with a `NoSuchMethodError` the in-memory
tests never see. `MainSuite` loads YAML through Aspen to catch that.

**JDK.** JDK 22 or later, as Aspen needs. The test JVM runs with `--enable-native-access=ALL-UNNAMED` (zstd-jni and
Netty load native code) and, on JDK 23 and later, `--sun-misc-unsafe-memory-access=allow` (Scala's lazy vals), which
silence the JDK's warnings at startup; so do the JVM `sbt run` forks for the program and the launcher's. The second flag exists from JDK
23 only and an unknown flag stops the JVM, so `build.sbt` adds it only when the JDK sbt runs on (which the forked JVMs
use) is 23 or later (`quietJdkFlags`). The tests' JVM also opens `java.base` packages to Gryo (see Conformance).
