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
BigDecimal is canonical but not order-preserving, which a later index design revisits.

Other types (including null, `Character` and arbitrary objects) are refused with TinkerPop's
`Property.Exceptions.dataTypeOfPropertyValueNotSupported`. Bytes that are not in this format (no version byte 1, an
unknown tag, or malformed) decode as their raw `byte[]`, so values written by other users of the database stay readable.
Decoded collections are `java.util` List, Set (insertion ordered) and Map. Scala `BigInt`, `BigDecimal`, `Seq`, `Set` and
`Map` are accepted on encode and decode as the `java.math` and `java.util` types. A Set drops elements that encode
equally (0.0 and -0.0, two NaNs); a Map whose keys encode equally is refused.
A String payload that is not well-formed UTF-8 decodes as the raw `byte[]`.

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
