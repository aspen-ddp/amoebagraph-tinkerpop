## Project Overview

amoebagraph-tinkerpop is an Apache TinkerPop 3.8 graph provider over AmoebaGraph, a graph database library on Aspen,
written in Scala 3: an embedded implementation of TinkerPop's Structure API, and an `amoebagraph-gremlin serve`
command hosting it in Gremlin Server (`./amoebagraph-gremlin`, a launcher script at the root, runs the program).
`docs/Design.md` describes the design as implemented; `docs/Setup.md` is the user's guide from building Aspen and
AmoebaGraph to a served database (keep its commands working). The dated specs in `docs/superpowers/specs/` record how
each part was decided (`2026-12-10-amoebagraph-tinkerpop-design.md` first); open work is in `Backlog.txt`.

**Keep `docs/Design.md` current.** Every important design decision, and every change that affects what it describes
(stored formats, features, limits, defaults, opt-outs, operational requirements), updates `docs/Design.md` in the same
change.

## AmoebaGraph and Aspen are libraries here
- `sbt publishLocal` in an AmoebaGraph checkout (normally `../amoebagraph`) and in an Aspen checkout (normally
  `../aspen`) publishes their classes and their test fixtures. **Rerun it after every change to either**, or this
  repository keeps building against the old jars
- This is an ordinary user of both, with no special access to their internals. If something needed is
  `private[amoebagraph]`, internal (`amoebagraph.impl`) or `private[aspen]`, it becomes public API there first (with
  its own tests and `docs/Design.md`), then `sbt publishLocal`. Do not put code in a package under
  `io.github.aspen_ddp.amoebagraph` (a subpackage sees its parent's `private[amoebagraph]`) or
  `io.github.aspen_ddp.aspen`. `BoundarySuite` enforces this, and that main code uses neither AmoebaGraph's `impl`,
  Aspen's server nor the `aspen` program
- Read AmoebaGraph's `CLAUDE.md` and Aspen's root `CLAUDE.md` before any change touching their use
- Every AspenClient used with a database must register `GraphDatabase.typeFactories` (its `userTypeFactories`).
  This project adds no Aspen types of its own, so Aspen hosts need only AmoebaGraph's jar loaded, not this one
- Shared libraries (scaffeine, scribe, scopt, os-lib) come with Aspen, in its versions. `build.sbt` lists only what
  Aspen and AmoebaGraph do not use

## Layout
Package root: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/`

| Path | Holds |
|---|---|
| (root) | `AmoebaTinkerGraph` (the `Graph`; its companion opens one and registers the strategies), `AmoebaVertex`, `AmoebaEdge`, `AmoebaVertexProperty`, `AmoebaProperty`, `AmoebaTransaction` (thread-local, over `GraphTransaction`), `AmoebaFeatures`, `IndexErrors` (`UniqueConstraintViolation`, `IndexedValueRefused`), `RawId` (the id of a `GraphId` this project did not encode) |
| `codec` | `IdCodec`, `ValueCodec`: ids and property values to and from AmoebaGraph's bytes |
| `impl` | `Blocking` (awaiting futures, error translation), `WalkIterator` (a push walk as a `CloseableIterator`), `ErrorText` (an error as the one-line message the command line prints) |
| `strategy` | `AmoebaGraphStep`, `AmoebaGraphStepStrategy`; `IndexProbe` (`has` conditions as index probes), `IndexPlan` (which index answers a label) |
| `service` | `IndexServices`: the `amoeba.index.declare`, `.drop` and `.list` `g.call()` services |
| `server` | `GremlinService`: Gremlin Server configured in code, open or secured (`Security`); `GremlinLangOnly` and its channelizer, refusing what Groovy would evaluate and running authentication off the event loops; `OriginCheck`, refusing WebSocket handshakes of web pages of other origins; `ServedTraversalSource`, refusing `io()`; `ServerTls` (`TlsSetting`, `LoadedTls`) and `SelfSigned`, the TLS context and `--tls-dir`'s certificate; `AmoebaAuthenticator`, logins against the database's users; `UserRefresh`, their snapshot, reloaded every 10 seconds |
| `cmdline` | `TinkerpopArgs` (with `TlsOptions`), `Main`: the command line program |

Tests, in `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/`: `BlockingAspen` (a real-threaded in-memory
Aspen that application threads may block on; `BlockingAspen.shared` for the conformance suites), `BoundarySuite`, a
suite per part (`IndexProbeSuite`, `IndexUseSuite`, `IndexErrorsSuite`, `IndexServicesSuite` for property indexes), and `conformance/` (`AmoebaGraphProvider` and `AmoebaTestGraphs`, `AmoebaWorld`, `AmoebaIndexedWorld`), with the structure
suite, `AmoebaStructureStandardTest`, and the process feature tests, `AmoebaFeatureTest` (Cucumber), and `AmoebaIndexedFeatureTest` (the same with property
indexes declared; opt-in, see below), in
`src/test/java/.../conformance/` (a JUnit 4 runner is simplest declared in Java).
The indexed feature tests run only with `AMOEBA_INDEXED_FEATURES` set (two upstream bugs, `Backlog.txt`):
`AMOEBA_INDEXED_FEATURES=1 sbt 'testOnly *AmoebaIndexedFeatureTest'`.
One TinkerPop test class alone: `GREMLIN_TESTS=<its full name> sbt 'testOnly *AmoebaStructureStandardTest'`.
Some feature scenarios alone, by a regular expression on their names:
`sbt 'set Test/javaOptions += "-Dcucumber.filter.name=<regex>"' 'testOnly *AmoebaFeatureTest'`.

## Building and Testing
- `sbt test`, or `sbt 'testOnly *TestName -- -z "test substring"'` for one ScalaTest test
- Tests fork a JVM (`Test / fork`): TinkerPop's suites and Netty prefer a clean one. TinkerPop's suites are JUnit 4
  runners, run through `junit-interface`
- Tests run a whole Aspen system in memory with Aspen's fixtures (`TestNetwork`), which come from its test jar. Use
  `BlockingAspen`, not `IntegrationTestSuite` or `GraphTestSuite`: their serial execution context cannot be blocked on,
  and TinkerPop's API blocks

## Development Rules
- Prefer Scala 3 "quiet mode" syntax. Braces should still be used when they clearly enhance readability
- Prefer indented if/then/else syntax. Avoid single lines e.g. "if a == 1 then value" unless it enhances readability
- Crash-only: there is no clean shutdown process
- Never block on a thread of the Aspen client's own execution context (`client.clientContext`): it deadlocks
- This project's main code never creates databases: `open` and `serve` load one, and fail if it is absent
- Unsupported TinkerPop features are declared unsupported in `Graph.Features`, never faked. Each conformance opt-out
  (`@OptOut`, or a feature scenario skipped in `AmoebaWorld`) carries its test name and a one-line reason and is listed
  in `docs/Design.md`, section "Conformance"
- `serve` defaults: `--host 127.0.0.1`, `--port 8182`, `--workers 256`, `--evaluation-timeout 10m`, no TLS. Open (no
  TLS) only on a loopback host and for a database with no users; with TLS, logins are always required
- Aspen's invariants apply to any direct Aspen use: every transaction updates each object at most once, contains a pin,
  and stores the pointer of every object it allocates
