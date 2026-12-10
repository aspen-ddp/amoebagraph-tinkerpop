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

Not included (this version): property indexes (lookups by property value scan), multi-properties and meta-properties,
`GraphComputer`, graph variables, full-text or geo search, Groovy script evaluation in the server, and server
authentication or TLS.

## Identifiers

`codec.IdCodec` maps TinkerPop ids (Java objects) to AmoebaGraph's `GraphId` and back.

- Accepted ids: `Byte`, `Short`, `Integer` and `Long` are all stored as `TypedId.LongId`, so `g.V(1)` and `g.V(1L)` find
  the same vertex; `String` as `StringId`; `UUID` as `UuidId`. An `Element` stands for its `id()`. Any other type,
  floating point numbers included (equality is unreliable), is refused, and `IdCodec.isSupported` says which.
- `element.id()` returns the decoded `Long`, `String` or `UUID`. The string `"1"` and the number `1` are different ids.
- A stored `GraphId` that is not a long, string or UUID `TypedId` (an `IntId`, `FloatId` or `DoubleId`, or bytes written
  through AmoebaGraph's API directly) is exposed as a `RawId` wrapping its bytes, printed as `raw:` and the hex bytes.
  Passing a `RawId` back as an id gives the same `GraphId`, so such vertices stay reachable.
- Without a supplied id, the provider generates a random UUID (`UuidId`), for vertices and edges alike.

## Property values

To be written.

## Elements and transactions

To be written.

## Reads and walks

To be written.

## Server

`server.GremlinService.start(graph, options)` runs Gremlin Server (3.8.2) in the calling JVM, configured in code: no
YAML file and no `graphs` entries. It starts the server, then puts the one graph into the server's `GraphManager` as
`graph` with its traversal source as `g`. The settings it sets:

- `host` (default `127.0.0.1`) and `port` (default `8182`, Gremlin Server's). There is no authentication or TLS:
  listening on loopback is the only protection, and another host opens the server to the network.
- `gremlinPool`, the worker pool (default 256). Every request blocks its worker on Aspen I/O, so the pool is sized as
  `amoebafs serve` sizes its NFS workers, not by the processor count.
- `evaluationTimeout` (default 10 minutes, Gremlin Server's is 30 seconds), the longest a request may run.
- Serializers: GraphBinary (`GraphBinaryMessageSerializerV1`) only, which the Java driver uses by default.
- Script engines: `gremlin-lang` only, in place of the default `gremlin-groovy`. It parses Gremlin as a language and
  runs no arbitrary code; Groovy scripts are not evaluated.

Gremlin Server's Groovy cannot be left out of the dependencies, though it is never configured: excluding
`gremlin-groovy` fails at start (`ServerGremlinExecutor` holds a `groovy.engine.GremlinExecutor`), and excluding
Groovy itself (`org.apache.groovy`) fails too (`GremlinExecutor` loads `GroovyScriptEngineImpl`).

## Conformance

To be written.

## Operational requirements

**Netty.** Aspen uses Netty 4.2.19; Gremlin Server 3.8.2 and its driver bring Netty 4.1.137 (through `netty-all`).
`build.sbt` forces every Netty module to Aspen's version (`nettyVersion`, in `dependencyOverrides`), `netty-all`
included, so the class path holds one Netty, 4.2.19, with no class in two jars (left alone, 4.1's `netty-codec` would
repeat classes of 4.2's `netty-codec-base`, and which copy loaded would depend on the class path's order). Gremlin
Server runs on 4.2, which keeps 4.1's API, beside an Aspen client in one JVM (`GremlinServiceSuite`), with no shading or
separate class loader. `netty-all` 4.2 also brings modules 4.1's did not (HTTP/3, QUIC, io_uring, marshalling,
protobuf codecs); nothing else on the class path changes. A Netty module added to the build later goes into the
override list too.

The test JVM runs with `--enable-native-access=ALL-UNNAMED` (zstd-jni and Netty load native code) and
`--sun-misc-unsafe-memory-access=allow` (Scala's lazy vals), which silence the JDK's warnings at startup; the server
program will want the same.
