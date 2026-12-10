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

To be written.

## Property values

To be written.

## Elements and transactions

To be written.

## Reads and walks

To be written.

## Server

To be written.

## Conformance

To be written.

## Operational requirements

To be written.
