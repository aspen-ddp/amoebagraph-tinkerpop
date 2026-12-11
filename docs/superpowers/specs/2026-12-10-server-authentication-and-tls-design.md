# Server authentication and TLS

Date: 2026-12-10. Spans two repositories: AmoebaGraph (`../amoebagraph`, the user store and its commands) and
amoebagraph-tinkerpop (this one, the server). It settles the `Backlog.txt` item "Server authentication and TLS".

## Intent

`amoebagraph-tinkerpop serve` today has no authentication and no TLS. Listening on loopback, the default, is its only
protection. The goal is a server that can be exposed to clients on remote machines. Connections are encrypted with
TLS, and clients log in with a username and password stored in the database itself, in Aspen.

## Goals

- TLS on the Gremlin Server WebSocket, with a certificate supplied by the operator (Let's Encrypt's PEM files work as
  they are) or, when none is supplied, a self-signed one generated once and reused across restarts.
- Username/password authentication (Gremlin's SASL PLAIN, which every TinkerPop driver supports), checked against
  users stored in the database's root.
- Users managed with the `amoebagraph` program, and through a public AmoebaGraph API.
- A non-loopback `serve` is never open: it refuses to start without TLS and authentication.

## Non-goals

- Authorization: every authenticated user has full read and write access to the database. Read-only or per-label
  users are later work, through Gremlin Server's authorization hook.
- Client certificate authentication (mutual TLS), Kerberos, tokens.
- Users shared across databases. Each database has its own users.
- Reloading a renewed certificate without a restart (below).
- The other notes of the Backlog item (`--allow-origin`, capping the per-request evaluation timeout, bounding
  sessions) stay in the Backlog. They become easier once authentication exists, but are separate changes.

## Anti-goals

- A password stored in a recoverable form, or a password sent over an unencrypted connection. Authentication is only
  ever on with TLS.
- A self-signed certificate regenerated on every start: clients that pinned or trusted it would break each time.
- AmoebaGraph or the server doing Aspen I/O or slow hashing on a Netty event loop, or blocking on the Aspen client's
  own execution context.
- Any change to how existing databases are read: a database created before this change keeps working, with no users,
  until one is added.

## Constraints

- amoebagraph-tinkerpop is an ordinary user of AmoebaGraph. The user store is public AmoebaGraph API and must not
  depend on `impl` (`BoundarySuite`). AmoebaGraph is an ordinary user of Aspen (`AspenBoundarySuite`).
- Aspen's invariants hold for every transaction: each object updated at most once, a pin, and the pointer of every
  allocated object stored.
- Persisted formats go in `src/main/protobuf/amoebagraph.proto` in AmoebaGraph, which does not import Aspen's
  `codec.proto`.
- `GremlinLangOnlyChannelizer` stays the channelizer. It extends `WebSocketChannelizer`, which supports Gremlin Server's
  authentication handler and SSL settings.
- Gremlin Server's SASL handler (`SaslAuthenticationHandler`) calls the authenticator's `newSaslNegotiator` and
  `evaluateResponse` directly from `channelRead`, on a Netty event loop. `threadPoolWorker` defaults to 1, so one slow
  call stalls every connection's I/O.
- Aspen's own certificates (`CertificateAuthority`, `AspenClient.createTLSCertificate`) identify a host by a UUID
  (`CN=<uuid>`, `urn:uuid` SAN) and carry no host name. A TinkerPop driver verifying host names rejects them, so they
  are not used for the Gremlin server. Aspen's BouncyCastle code is the model for generating the self-signed
  certificate, and `SecretFile` for writing its key.
- Gremlin Server's own key store setting reads JKS or PKCS#12 only, and watches that file for changes. PEM is not
  supported there. `Settings.SslSettings.overrideSslContext(SslContext)` takes a Netty `SslContext` built in code.
- Both `docs/Design.md` files are updated in the same change as what they describe, with this project's `README.md` and
  `serve`'s help text.

## Approaches

**A. AmoebaGraph owns a user store (chosen).** AmoebaGraph gains a public user store per database: the users in a
KeyValue TKVL reached from the database root, passwords hashed by AmoebaGraph, and `user` commands in the `amoebagraph`
program. The server's authenticator calls AmoebaGraph's check. AmoebaGraph keeps sole control of its root's format. Any
later frontend, not only Gremlin, gets the same users, and the password hashing lives and is tested in one place. The
cost: a concept the library's own graph API does not use.

**B. AmoebaGraph offers generic named tables on the root; amoebagraph-tinkerpop owns the credentials.** AmoebaGraph
would expose only "the KeyValue table named X of this database". This keeps it agnostic, but it is a general extension
point built for one use. A second frontend would have to copy tinkerpop's format, and two projects would share the root
with neither owning its content.

**C. A credentials file on disk, as Gremlin's own configurations do.** Not taken: the request was to store users in
Aspen, and a file goes stale across several servers of one database.

A was chosen. Storing users in a database's root, rather than in a root shared by every AmoebaGraph database, follows
from what exists: there is no AmoebaGraph-wide root object. A database is a name in Aspen's registry namespace
`"amoebagraph"` pointing at its own root KeyValue object, and `serve` serves one database.

## Design

### AmoebaGraph: the user store

**Where.** A new key in the database root, `users`, holds the pointer of a host KeyValue object rooting a KeyValue TKVL,
with the same structure as the index hosts. The key is absent from a database with no users ever added, including every
existing database. `DatabaseRoot.decode` treats it as optional. Absent and empty both mean "no users".

**The first add creates it.** It is one Aspen transaction: allocate the host (from the index allocator), write the
user's entry, and update the root to add the `users` key, requiring the root's revision. Two first adds racing each
other: one wins the root revision; the other retries, reads the key, and adds into the existing tree. Every later add or
remove is a TKVL insert or delete in the tree.

**An entry.** Key: the user name as UTF-8 bytes. Value: a protobuf record, `UserCredential`, in `amoebagraph.proto`,
holding the hash algorithm's name, its iteration count, the salt and the derived hash. The algorithm and its cost are
stored so they can change later without breaking existing entries.

**Hashing (my call).** PBKDF2-HMAC-SHA256 from the JDK (`SecretKeyFactory`), so no new dependency, with a random
16-byte salt per user and a 32-byte hash. The iteration count is a constant in AmoebaGraph, stored with each entry. The
builder picks it: high enough for an offline attack on a leaked root to be expensive, and low enough for the server's
check to meet the event-loop constraint (below). The comparison is constant-time (`MessageDigest.isEqual`).

**Names and passwords (my call).** A name is 1 to 256 bytes of UTF-8 with no control characters, case-sensitive,
and no longer than the database's index key limit, so the users tree's nodes (index node size, index allocator) always
split as `Limits.indexNodeFloor` guarantees for the index trees. A password is 1 to 1024 bytes as raw UTF-8, with no
Unicode normalisation. AmoebaGraph refuses others with an `InvalidConfig`-style error of its own, `InvalidUser`. The
server's check refuses an over-long password before hashing it.

**The API**, on `GraphDatabase` (names are the builder's):

- `putUser(name, password): Future[Unit]`: adds the user, or replaces the user's password.
- `removeUser(name): Future[Boolean]`: whether the user existed.
- `listUsers(): Future[List[String]]`
- `users(): Future[UserSnapshot]`: every entry at once, as an immutable snapshot whose `check(name, password):
  Boolean` hashes and compares in memory with no I/O. This is what a server polls. A direct `checkUser(name, password):
  Future[Boolean]` reading one entry is also offered.

`putUser` and `removeUser` are not transactional with graph writes, and need not be. They complete once their
transaction commits. Concurrent changes to one user are last-writer-wins under the TKVL's own retries: a replace
racing a remove ends with whichever committed last. `putUser` either inserts or replaces, so its retry does whichever
applies then. Removing the last user leaves an empty tree and the `users` key in place.

**Commands**, in the `amoebagraph` program: `user add <client-config-file> <database> <name>`, `user remove ...
<name>`, and `user list ... <database>`. `user add` reads the password from the terminal without echo, and asks for it
twice (`System.console().readPassword`). With no console, as in a script, it reads one line from standard input. A
password is never accepted as an argument, since arguments show in `ps` and shell history.

### amoebagraph-tinkerpop: the server

**Two modes.**
- *Open*: as today, with no TLS and no authentication. Only allowed when `--host` is a loopback address and the
  database has no users. Once a database has a user it is protected: an open `serve` of it fails with `Error:
  database '<name>' has users; give --tls-dir, or --tls-cert and --tls-key` and exit 1, even on loopback. The check
  is the users read `serve` makes before listening, so a user added to a database already being served open takes
  effect at its next start (the decision: adding users is the signal that a database is protected).
- *Secured*: TLS and authentication together, the same on loopback as elsewhere. Chosen by `--tls-cert`/`--tls-key`
  or `--tls-dir`. A non-loopback `--host` without either fails at argument parsing: `--host <h> is not a loopback
  address: give --tls-cert and --tls-key, or --tls-dir`. `--tls-name` without `--tls-dir` is an argument error.

**Loopback (my call).** `--host` is loopback when it is the name `localhost` (any case) or an IP literal that is a
loopback address (`127.0.0.0/8`, `::1` in any spelling). Nothing is resolved: any other name, and the wildcards
`0.0.0.0` and `::`, count as non-loopback. `announcement`'s existing check, which resolves, is replaced by this one.

The open-mode warning in `announcement` goes away, since a non-loopback open server can no longer start.

**TLS options.**

| Option | |
|---|---|
| `--tls-cert <file>` | PEM certificate chain, leaf first (Let's Encrypt's `fullchain.pem`). Needs `--tls-key` |
| `--tls-key <file>` | PEM private key, PKCS#8, RSA or EC, unencrypted (Let's Encrypt's `privkey.pem`). Needs `--tls-cert` |
| `--tls-dir <dir>` | The self-signed certificate's directory. Excludes `--tls-cert`/`--tls-key` |
| `--tls-name <name>` | Repeatable. An extra DNS name or IP address for a certificate generated in `--tls-dir` |

**Supplied certificates.** Both files are read once at start and given to Gremlin Server as a Netty `SslContext`
(`SslSettings.overrideSslContext`), TLS 1.2 and 1.3 only. PEM is read in code (BouncyCastle, which comes with Aspen),
not converted to a key store file. A file that is missing or unreadable, or a key that does not match the certificate,
fails `serve` with a one-line error and exit 1. **A renewed certificate takes effect on restart.** This fits a
crash-only program and certbot's `--deploy-hook` restarting `serve`; README documents it. Automatic reload is left to
the Backlog.

**Self-signed certificates (`--tls-dir`).** The first start with an empty or missing directory creates it (mode 0700)
and generates an EC P-256 key and a self-signed certificate valid for 10 years. Its subject is `CN=AmoebaGraph Gremlin
Server`. It has `basicConstraints CA:false`, `serverAuth` EKU, and SANs: `localhost`, `127.0.0.1`, `::1`, the `--host`
value unless it is a wildcard, the machine's name (plain and canonical, as `InetAddress.getLocalHost` gives it), every
address of its network interfaces, and every `--tls-name`. The files are `cert.pem` (0644) and `key.pem` (0600,
written with Aspen's `SecretFile` or its equivalent). Later starts reuse them as they are. A changed `--host` or
`--tls-name` does not regenerate them; deleting the files does. A directory holding only one of the two files fails
`serve`. A directory with other content is fine. The directory is not shared between machines, but two `serve`
processes on one machine may share it. Generation writes the files with `createNew`, so a lost race reads the
winner's.

**What `serve` prints in secured mode.** It prints `AmoebaGraph Gremlin Server listening on <host>:<port> (TLS),
database <name>`, then the certificate's SHA-256 fingerprint and, for a generated one, its path, so a client can
verify or pin it. TinkerPop clients connect with `wss://` (`Cluster.build().enableSsl(true)`) and must trust the
self-signed certificate explicitly (a trust store holding `cert.pem`). README gives the Java and Python recipes.

**Authentication.** Secured mode sets Gremlin Server's `authentication.authenticator` to a new
`server.AmoebaAuthenticator`, and passes it the `GraphDatabase` through `authentication.config`, an in-code
`Map[String, AnyRef]`: no static state. It answers SASL PLAIN (the only scheme `WebSocketChannelizer`'s
`SaslAuthenticationHandler` uses; the server speaks no plain HTTP, so there is no HTTP Basic) with the
`AuthenticatedUser` of the name. A wrong name or password fails with Gremlin's `AuthenticationException`, with the same
message for both, and is logged with the remote address and name at info level.

**Keeping the event loop free (my call).** The authenticator never reads Aspen on the event loop. It holds the
latest `UserSnapshot`. The first is read by `serve` before the server listens (that read is also the no-users check).
It then refreshes in the background every 10 seconds (on a scheduler of its own, never the Aspen
client's context). A user added or removed takes effect within about 10 seconds of the command; README and `user`'s
help say so. A connection already authenticated stays authenticated: removing a user does not cut its open
connections. A refresh that fails keeps the last snapshot and logs a warning, so
an Aspen outage neither locks everyone out nor cuts a removal short for longer than the outage (in which the database
cannot be used anyway). A refresh finding no users keeps serving, with no one able to log in. The PBKDF2 check does run on the event loop. Either the iteration count keeps it to a few milliseconds,
or the builder moves the authentication handler onto an `EventExecutorGroup` of its own in
`GremlinLangOnlyChannelizer` and keeps the count higher. The builder chooses, and records the choice and its measured
cost in `docs/Design.md`.

**Secured mode with no users.** `serve` refuses to start: `Error: database '<name>' has no users; add one with
amoebagraph user add`. Otherwise no one could connect.

**The Origin check** stays as it is, in both modes. In secured mode it is defence in depth against cross-site
WebSocket hijacking: a web page cannot complete SASL without a password, but there is no reason to let it try.

**`GremlinService.Options`** gains a TLS setting (none, files, or a directory with extra names), and a way to hand the
authenticator the database. `Main.startServing` keeps being the testable whole of `serve` after the client is made.

## Testing

- AmoebaGraph: the store on the in-memory Aspen. That covers the first add creating the key, racing first adds, add,
  replace, remove and list, `check` against a wrong password and an absent user, and a database created before the
  change (root without `users`). The `user` commands get argument tests, plus a password from standard input.
- amoebagraph-tinkerpop: a server in secured mode with a generated certificate, connected to by the Java driver with
  the certificate as trust and the right credentials (works), a wrong password, an unknown user, and no credentials
  (each refused). Also a reconnect after `--tls-dir` reuse (same fingerprint), supplied PEM files, mismatched cert and
  key, argument refusals (non-loopback without TLS, open mode on a database with users, `--tls-dir` with `--tls-cert`, `--tls-cert` alone), no users, and a
  user added while serving becoming valid after a refresh (with a refresh interval the test can shorten).

## Left to the builder

- API and class names, and where the snapshot's refresh interval is configured for tests.
- The PBKDF2 iteration count, and whether authentication moves off the event loop (above).
- Whether the `user` commands share code with `create` for opening the database.
- The exact help and error wording, keeping the style of the existing commands.
