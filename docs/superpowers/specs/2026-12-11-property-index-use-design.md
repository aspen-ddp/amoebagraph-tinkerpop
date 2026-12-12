# Using AmoebaGraph's property indexes

Date: 2026-12-11. Spans two repositories: AmoebaGraph (`../amoebagraph`, a label listing API) and
amoebagraph-tinkerpop (this one). It settles the `Backlog.txt` item "Using AmoebaGraph's property indexes", item 3 of
`../Todo.txt`.

## Intent

Lookups by property value, `g.V().has('person', 'email', x)`, are the usual way into a graph. Today they scan: the
label's tree when the traversal names a label, otherwise every vertex. AmoebaGraph now has declared property indexes,
on vertex labels and on edge labels, kept exact by the commits that change the data. This change makes the provider
answer such lookups from those indexes, for vertices and for edges, without changing any result, and lets
applications and operators manage the indexes through Gremlin itself.

## Goals

- `g.V()` and `g.E()` steps whose folded `has()` conditions an index can serve are answered from `Ready` indexes:
  equality (`eq`, `within`), ranges (`gt`, `gte`, `lt`, `lte`, and `between` / `inside`, which arrive as two
  conditions on one key), and `TextP.startingWith`.
- Results are identical to a scan's for every traversal, in and out of transactions. TinkerPop's process feature
  tests pass unchanged with indexes declared.
- A traversal naming no label uses indexes too, label by label (below).
- Index management through `g.call()` services: declare, drop, list. Open to every client that may connect.
- `profile()` reports, per graph step, whether and how each label was answered (index or walk).
- `UniqueValueInUse` and `IndexedValueTooLarge` surface as errors an application can recognise.

## Non-goals

- New value encodings. BigDecimal (tag 9) stays non order-preserving; ranges cover all of its values and filter
  (below).
- Pushing `order().by(key)` or `has(key)` (existence, which TinkerPop compiles to a traversal filter, not a
  `HasContainer`) into indexes. `neq`, `without`, `outside`, and the other text predicates are not served.
- Composite indexes, index use past the graph step (e.g. `out().has(...)`).
- A cache of index definitions or labels (approach C below). Added later if unlabelled lookups prove hot.
- Authorization of index management. A Backlog note records it as a future enhancement.
- Index use on a `GraphComputer` (not supported by the provider).

## Anti-goals

- Any traversal whose result depends on whether an index exists, is building, or was used.
- A partial answer: an index that is `Building` or `Failed` is never used.
- I/O while compiling a traversal (strategy application).

## Constraints

- This project is an ordinary user of AmoebaGraph: what it needs becomes AmoebaGraph public API first (with tests and
  AmoebaGraph's `docs/Design.md`), then `sbt publishLocal` there.
- AmoebaGraph's index values are opaque bytes: exact lookups compare bytes, ranges order by unsigned bytes. The provider
  stores values with `codec.ValueCodec` (version byte, tag, payload), canonical and, but for BigDecimal,
  order-preserving within a tag.
- AmoebaGraph lookups are not isolated, as walks are not; in a `GraphTransaction` they overlay its buffered writes.
- Never block on the Aspen client's context; walks run as push walks through `impl.WalkIterator`.

## Approaches considered

When the provider chooses between an index and a walk:

- **A. At run time (chosen).** The strategy only folds `has()` steps into `AmoebaGraphStep`, as now. Each time the step
  supplies its iterator it reads the index definitions, plans each label (index or walk), and runs it; an index found
  absent or not ready at lookup falls back to the label's walk. No I/O at compile time, never stale, and `profile()`
  shows what happened. `explain()` cannot say whether an index will be used.
- **B. At strategy time, from a cached definition list** refreshed every few seconds. `explain()` shows the choice, but
  adds staleness and a refresh thread, and still needs A's run-time fallback for a dropped index.
- **C. A, plus a short-lived cache for unlabelled lookups.** Saves the label listing and catalog read per unlabelled
  step. Deferred: add if measurements call for it.

A was chosen: simplest, cannot be wrong, and `profile()` is where to see whether a lookup scanned.

For management, through `call()` services open to everyone was chosen over only the embedded API plus AmoebaGraph's
command line (remote applications could not manage indexes) and over a JanusGraph-style management object (embedded
only, which `graph.db` already gives).

## Design

### 1. AmoebaGraph: label listing (prerequisite, in `../amoebagraph`)

`GraphReads` gains `foreachVertexLabel(fn: String => Future[Unit])` and `foreachEdgeLabel(fn)`: each label in the
vertex (edge) label index, in label order. A label whose tree is empty but not yet deleted by the sweep may be
listed. `GraphTransaction`'s versions also list each label of a vertex (edge) the transaction adds that the index does
not yet hold, merged in order; a label emptied by the transaction's removals may still be listed. A listing records
nothing in the read set and is not isolated. Tests, AmoebaGraph's `docs/Design.md`, `sbt publishLocal`.

Extra labels are harmless to the provider (an empty label walk); a missing one would lose results, hence the
transaction merge.

### 2. From `has()` conditions to index probes

`AmoebaGraphStep` keeps every folded container as a filter, as now. So an index answer need only be a **superset** of
what the containers accept on that key; the filter makes it exact. This one rule settles numeric equality, string
ordering, BigDecimal and datetimes. Where Gremlin's equality or ordering is looser than, or differs from, byte order,
the probe widens; where unsure, the condition is not served.

A **probe** is a set of exact byte values and byte ranges on one key. Conditions on one key are combined (a `between`
arrives split in two by `addHasContainer`): equality sets intersect, ranges intersect. Per predicate value type:

- **Numbers** (Byte, Short, Integer, Long, Float, Double, BigInteger, BigDecimal; Gremlin treats `1`, `1L`, `1.0` as
  equal and compares across types):
  - `eq(v)`: one exact value per numeric type in which `v` is exactly representable (checked through `BigDecimal`),
    encoded as that type. BigDecimal's encoding is canonical, so equality works.
  - Ranges: one range per tag 2 to 8, bounds converted to that type rounding outward (a bound not exactly
    representable becomes inclusive at the rounded value; one past the type's range makes that side open, or the
    type's range empty). Tag 9 (BigDecimal): the whole tag. NaN (stored canonically, ordered last) may fall in a probe;
    the filter drops it.
- **Strings**: UTF-8 bytes order by code point, Gremlin's comparisons by `String.compareTo` (UTF-16). They differ only
  where a character at or above U+D800 decides. Gremlin's order wins: an equality probe is exact; a range bound
  containing such a character is cut at the first one (lower bound: the prefix, inclusive; upper bound: the prefix's
  bytes followed by `0xFF`, exclusive), which only widens the range, as a bound of characters below U+D800 compares
  alike in both orders. `startingWith(p)`: the range from `p` (inclusive) to `p`'s bytes followed by `0xFF`
  (exclusive).
- **Date**: exact and ranges as encoded.
- **OffsetDateTime** (encoded instant, then offset): the builder confirms how Gremlin 3.8 compares and equates
  datetimes; equality and ranges then probe the instant's whole span of offsets, a superset in either case.
- **Boolean, UUID**: equality only.
- **Anything else** (collections, byte arrays, values `ValueCodec` cannot encode, `null`): not served. Collection
  equality follows Gremlin's element-wise numeric rules, which exact bytes would miss.

`within(...)` is the union of its values' equality probes; duplicate encodings are dropped. Each vertex (edge) holds one
value per key, and probes of different exact values or of different tags are disjoint, so a probe yields each element
at most once.

**Choosing the key.** Several keys may have probes. Per label, the step uses the first key, in this order, with a
`Ready` index on that label: a unique index's equality probe, any equality probe, a range bounded on both sides or a
`startingWith`, a range open on one side; ties by fewest probe parts, then container order.

### 3. Planning and running a step (approach A)

When `AmoebaGraphStep` supplies its iterator, with no ids, and at least one container yields a probe:

1. Read the definitions (`db.listIndexes()`: one catalog read, plus a progress read per `Building` index).
2. The labels: those of the `T.label` `eq` / `within` container, as for label walks today; with none, and only if some
   probed key has a `Ready` index of this element kind on any label, the transaction's label listing (section 1),
   filtered by any `T.label` containers. Otherwise the step walks as it does today, with no listing.
3. Per label: the chosen index's lookups (`foreachVertexWithValue` / `foreachVertexInRange`, or the edge versions, on
   the thread's `GraphTransaction`), one probe part after another; or, with no usable index, the label's walk.
   Labels partition elements, so mixing index and walk across labels is exact.
4. The containers filter the result, as today.

**Fallback.** A lookup failing `IndexNotFound` or `IndexNotReady` (a race with a drop or a definition change) before
yielding anything is replaced by the label's walk; so is one failing `IndexedValueTooLarge` (a transaction lookup over
a buffered value its commit will refuse), so the error surfaces at commit as it would without indexes. A lookup
failing after it yielded elements (an index dropped mid-walk) fails the traversal with an error naming the index:
switching to the walk then would repeat elements. Other errors propagate as walk errors do today.

The iterator stays lazy (`WalkIterator`), closes on `limit()` and reset, and keeps the clone rules of today's step.
Result order is unspecified, as today.

### 4. `profile()` and `explain()`

`AmoebaGraphStep` implements TinkerPop's `Profiling` and annotates its metrics with the plan actually run, per label,
e.g. `person: index email (eq, 2 probes); robot: label walk`, or `full walk`. `explain()` and `toString` are unchanged:
under approach A the choice is made at run time.

### 5. Errors

- **`UniqueValueInUse`** at commit: `AmoebaTransaction.doCommit` throws a new `UniqueConstraintViolation`, a
  `TransactionException` subclass in the root package, with the label and key (AmoebaGraph's error does not name the element kind), and
  AmoebaGraph's error as cause. When AmoebaGraph reports it as `ReadConflict` or `CommitOutcomeUnknown`, those surface as today.
- **`IndexedValueTooLarge`**: setting a property (vertex or edge, `property(...)`, `addVertex`, `addEdge`) whose
  encoded value exceeds `db.config.indexedValueLimit` reads the definitions, and if the element's label has a
  `Building` or `Ready` index on the key, refuses it at once with `IllegalArgumentException`, as other size errors are
  refused (`AmoebaTinkerGraph.sized`). Values within the limit cost no read. The commit remains authoritative (an index
  declared meanwhile): there it throws a new `IndexedValueRefused`, a `TransactionException` subclass, with the label
  and key.

### 6. Management services

`AmoebaTinkerGraph.getServiceRegistry` returns a registry with three `START` services, usable embedded and over Gremlin
Server (`g.call(...)` is gremlin-lang, so `GremlinLangOnly` passes it):

| Service | Parameters | Yields |
|---|---|---|
| `amoeba.index.declare` | `label`, `key` (required), `unique` (default false), `element` (`'vertex'` default, or `'edge'`) | one map describing the new index (`Building`) |
| `amoeba.index.drop` | `label`, `key`, `element` | one map describing the dropped index |
| `amoeba.index.list` | none | one map per index: `element`, `label`, `key`, `unique`, `state` (`Building`, `Ready`, `Failed`), `reason` (`Failed` only), `indexed` (`Building` only) |

Declaring returns once declared; the build runs on Aspen's hosts, and `amoeba.index.list` shows its progress. The
services act on the database at once, outside the thread's transaction, and are open to every connected client (open
mode, or any logged-in user). AmoebaGraph's errors (`IndexAlreadyExists`, `IndexNotFound`, `IndexCatalogFull`, limits)
and missing or ill-typed parameters fail the call with their message. Embedded applications may also use `graph.db`'s
API directly; no extra Scala API is added. AmoebaGraph's `declare-index`, `drop-index` and `list-indexes` commands stay
the operators' tools.

### 7. Testing

- **Probe translation**, as a unit suite with property-based checks: for random stored values and predicates
  (supplementary characters, U+E000 to U+FFFF, NaN, -0.0, infinities, type extremes, BigDecimals of many scales,
  datetimes of several offsets), every value the predicate accepts lies in the probe.
- **Step suite** (beside `LabelWalkSuite`), each check against the same traversal `withoutStrategies(...)`, vertices and
  edges: index use per label; fallback for absent, `Building` and `Failed` indexes; unlabelled lookups mixing indexes
  and walks; transactions (uncommitted adds, removals and value changes, a new label); `limit()` closing the lookup; an
  index dropped mid-walk; `profile()` annotations.
- **Errors**: unique violations and oversized values, at property set and at commit.
- **Services**: declare, list, drop, and their errors, embedded and through Gremlin Server with a driver.
- **Conformance**: a second Cucumber runner, `AmoebaIndexedFeatureTest`, whose world declares, on every toy graph
  database, an index on every (label, key) its vertices and edges hold, and waits for all to be `Ready`; for the empty
  graph, it declares before each scenario indexes on the (label, key) pairs the feature files write. Same skips as
  `AmoebaFeatureTest`. It also asserts that index lookups ran (a counter), so the run cannot pass vacuously. Index
  builds are Aspen system tasks: the builder confirms `BlockingAspen` runs them, and makes it if not.

### 8. Documentation

- `docs/Design.md`: a "Property indexes" section (probes, planning, fallback, profiling, errors, services); "Label
  walks" updated; "property indexes" removed from Not included; "Conformance" lists the second runner.
- `Backlog.txt`: the item removed; a new item, "Authorization of index management": the `amoeba.index.*` services are
  open to every connected client; add a permission check (e.g. an admin flag on users) when needed.
- `../Todo.txt`: item 3 marked done.
- `CLAUDE.md` layout table: new files.

## Left to the builder

- Class and file layout (e.g. a `strategy.IndexProbe`, a `service` package), and the exact `profile()` wording.
- How Gremlin 3.8 compares OffsetDateTime and mixed numerics, confirmed against TinkerPop's source, within the
  superset rule.
- Which (label, key) pairs the empty-graph scenarios need, and how the counter is exposed to tests.
