# amoebagraph-tinkerpop

amoebagraph-tinkerpop is an [Apache TinkerPop](https://tinkerpop.apache.org/) 3.8 graph provider over
[AmoebaGraph](https://github.com/aspen-ddp/amoebagraph), a graph database library on
[Aspen](https://github.com/aspen-ddp/aspen), a distributed transactional object store. It offers two ways in:

- **Embedded:** TinkerPop's Structure API over an AmoebaGraph database, so a JVM application runs Gremlin traversals
  in its own process, as an Aspen client.
- **Server:** the `amoebagraph-gremlin serve` command hosts a database in Gremlin Server, so applications in any
  language with a TinkerPop driver connect to it.

One TinkerPop transaction commits as one AmoebaGraph transaction, so readers never see a partial change. Unsupported
TinkerPop features (multi-properties, meta-properties, `GraphComputer`, graph variables) are declared unsupported,
never faked. Lookups by property value use AmoebaGraph's property indexes where they are declared (`amoeba.index.*`
services), and scan otherwise. `docs/Design.md` describes the
design; open work is in `Backlog.txt`.

## Building

It needs JDK 22 or later, as Aspen does. AmoebaGraph and Aspen are not published to a public repository yet. Run
`sbt publishLocal` in an Aspen checkout, then in an AmoebaGraph checkout (and again after any change to either), then:

    sbt test

## Creating a database

This project opens and serves existing databases only, so that a mistyped name fails rather than serving an empty new
database. Create one with AmoebaGraph's own program, against a running Aspen system (see Aspen's README for starting
one):

    export ASPEN_CLIENT_CONFIG=/tmp/aspen-test/aspen-client-config.yaml
    amoebagraph create social aspen-bootstrap

Both `amoebagraph` and `amoebagraph-gremlin` find the Aspen client config the way Aspen's own CLI does: `--config
<file>` or `--system <name>`, else the `ASPEN_CLIENT_CONFIG` or `ASPEN_SYSTEM` environment variable, else
`aspen-client-config.yaml` in the current directory or a parent. The examples below assume `ASPEN_CLIENT_CONFIG` is
set as above.

Every Aspen host of the system needs AmoebaGraph's jar loaded (see AmoebaGraph's README, "Registering AmoebaGraph's
types"); this project adds no Aspen types of its own.

## Embedded use

```scala
import io.github.aspen_ddp.amoebagraph.GraphDatabase
import io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
import org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal

// The application's Aspen client must register AmoebaGraph's types:
//   ClientSession.createAspenClient(session, cacheDir, GraphDatabase.typeFactories)
val db = Await.result(GraphDatabase.load(client, "social"), 10.seconds)
val graph = AmoebaTinkerGraph.open(db)
val g = traversal().`with`(graph)

g.addV("person").property(T.id, 1L).property("name", "ann").iterate()
graph.tx().commit()
```

The application's build must repeat the Netty dependency overrides of this project's `build.sbt`, which a published
POM does not carry: without them Netty 4.1 jars (from Gremlin Server) mix with Aspen's 4.2. In sbt:

```scala
val nettyVersion = "4.2.19.Final"
dependencyOverrides ++= Seq(
  "netty-all", "netty-common", "netty-buffer", "netty-transport", "netty-handler", "netty-resolver",
  "netty-codec", "netty-codec-base", "netty-codec-dns", "netty-codec-haproxy", "netty-codec-http",
  "netty-codec-http2", "netty-codec-memcache", "netty-codec-mqtt", "netty-codec-redis", "netty-codec-smtp",
  "netty-codec-socks", "netty-codec-stomp", "netty-codec-xml", "netty-handler-proxy", "netty-handler-ssl-ocsp",
  "netty-resolver-dns", "netty-resolver-dns-classes-macos", "netty-resolver-dns-native-macos",
  "netty-transport-classes-epoll", "netty-transport-classes-kqueue", "netty-transport-native-epoll",
  "netty-transport-native-kqueue", "netty-transport-native-unix-common", "netty-transport-rxtx",
  "netty-transport-sctp", "netty-transport-udt",
).map("io.netty" % _ % nettyVersion)
```

(Maven: the same versions in `<dependencyManagement>`.) On JDK 23 and later, run the JVM with
`--enable-native-access=ALL-UNNAMED --sun-misc-unsafe-memory-access=allow` to silence the JDK's warnings at startup
(the second flag does not exist before JDK 23).

Or through TinkerPop's `GraphFactory`, which makes an Aspen client of its own (closed with the graph):

```properties
gremlin.graph=io.github.aspen_ddp.amoebagraph_tinkerpop.AmoebaTinkerGraph
amoebagraph.client-config=/tmp/aspen-test/aspen-client-config.yaml
amoebagraph.database=social
# optional
amoebagraph.network-cache-dir=/var/cache/amoebagraph-tinkerpop
```

- `graph.tx()` is thread-local: each thread's reads and writes go through its own transaction, opened on first use and
  ended by `commit()` or `rollback()`. A commit with no writes commits nothing. A failed commit throws a
  `TransactionException` whose cause is AmoebaGraph's error: `ReadConflict` and `TooManyCollisions` mean nothing was
  committed and the work can be run again; `CommitOutcomeUnknown` means it may have committed.
- Finish or close a traversal's iterators before `commit()` or `rollback()`: one left open walks on in the
  transaction it started in, still seeing that transaction's writes, even rolled-back ones.
- Ids are `Long` (any integral number is stored as one, so `g.V(1)` finds `1L`), `String` or `UUID`; without one, a
  random UUID. Property values: booleans, numbers, strings, UUIDs, dates, byte arrays, and lists, sets and maps of them.
- **Never block on the Aspen client's own execution context** (`client.clientContext`), as from a callback of one of
  AmoebaGraph's futures. Every TinkerPop call blocks its thread on AmoebaGraph's futures, which complete on that
  context: a call made there deadlocks.

## Serving a database

    sbt compile
    ./amoebagraph-gremlin serve social

`amoebagraph-gremlin`, at the root of the checkout, runs the program in a JVM of its own. It may be linked onto the
`PATH` (`ln -s $PWD/amoebagraph-gremlin ~/bin/`), and paths in its arguments are relative to the directory it is run
from. It needs `java` (JDK 22 or later) from `JAVA_HOME` or the `PATH`. Its first run asks sbt for the classpath and
caches it in `target/`, renewed after a change to the build, `sbt clean`, or `sbt publishLocal` of Aspen or
AmoebaGraph. It does not compile: run `sbt compile` after changing the sources, or set `ASPEN_COMPILE=1` to have it
do so on every run. Options, before the database name:

| Option | Default | |
|---|---|---|
| `--host <address>` | `127.0.0.1` | address to listen on; any but loopback needs TLS (below) |
| `--port <port>` | `8182` | port to listen on |
| `--workers <count>` | `256` | Gremlin Server's worker threads; each request holds one for its Aspen I/O |
| `--evaluation-timeout <duration>` | `10m` | longest a request may run, such as `30s` |
| `--network-cache-dir <dir>` | none | caches network lookups across restarts; not shared by two processes |
| `--config <file>`, `--system <name>` | see above | the Aspen client config |
| `--bootstrap-host <host[:port]>` | | fetches the bootstrap config from this host first |
| `--tls-cert <file>`, `--tls-key <file>` | | TLS with your certificate (PEM chain, leaf first) and its PKCS#8 PEM key |
| `--tls-dir <dir>` | | TLS with a self-signed certificate kept in this directory |
| `--tls-name <name>` | | repeatable: another name or address for the certificate generated in `--tls-dir` |

`list` lists the databases. The server speaks GraphBinary, and evaluates traversals (without
lambdas) and `gremlin-lang` scripts (with the alias `g`); Groovy scripts and lambdas are refused. A sessionless
request commits when it succeeds; `g.tx()` (a session) spans requests until its `commit()` or `rollback()`. It is
stopped by killing it.

**Open or secured.** Without a TLS option the server is open: no TLS and no logins. It is allowed only on a loopback
address (`localhost`, `127.0.0.0/8`, `::1`), which keeps out other hosts but not other users and processes of the
machine, and only for a database with no users. Anything else needs it secured: TLS, and clients logging in as users
of the database (below). `serve --host 0.0.0.0` without a TLS option is refused.

Web pages cannot reach the server in either mode: it refuses (403) a WebSocket handshake whose `Origin` header is not
the server's own, which every browser sends. Clients that send no `Origin` (gremlinpython) or their own connection's
(the Java driver: `http://<host it connected to>:<port>`) pass when that host is `localhost`, a loopback or interface
address of the server's machine, the `--host` name, or the machine's own name. The Java driver sends a name even when
given an address (it reverse-resolves the address), so from another machine it passes only when that address's DNS
name is the server machine's own name, or the address has none. A Java driver using another name for the machine (a
DNS alias) is refused, and so is one reaching the server through a forwarded port (Docker's `-p 9000:8182`), with no
workaround yet (`Backlog.txt`: `serve --allow-origin`). Requests cannot reach the server's files or run code: `io()`
is refused, and so are Groovy scripts and lambdas.

### Java

```java
import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.apache.tinkerpop.gremlin.driver.remote.DriverRemoteConnection;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.structure.T;
import static org.apache.tinkerpop.gremlin.process.traversal.AnonymousTraversalSource.traversal;

Cluster cluster = Cluster.build("127.0.0.1").port(8182).create();
GraphTraversalSource g = traversal().with(DriverRemoteConnection.using(cluster, "g"));

g.addV("person").property(T.id, 1L).property("name", "ann").iterate();   // committed with the request
long people = g.V().hasLabel("person").count().next();

cluster.close();
```

### Python

```python
from gremlin_python.driver.driver_remote_connection import DriverRemoteConnection
from gremlin_python.process.anonymous_traversal import traversal
from gremlin_python.process.traversal import T

connection = DriverRemoteConnection('ws://127.0.0.1:8182/gremlin', 'g')
g = traversal().with_(connection)

g.add_v('person').property(T.id, 1).property('name', 'ann').iterate()
print(g.V().has_label('person').count().next())

connection.close()
```

### Securing the server

Add a user to the database with AmoebaGraph's program. It asks for the password twice on a terminal, or reads one line
of standard input; a password is never an argument:

    amoebagraph add-user social alice
    amoebagraph list-users social
    amoebagraph remove-user social alice

Once a database has a user, it is served secured only. A running server sees a user added or removed within about 10
seconds; a connection already logged in stays so when its user is removed. Every user can read and change the whole
database.

Then serve it with TLS. With a self-signed certificate, generated at the first start and reused after:

    ./amoebagraph-gremlin serve --host 0.0.0.0 --tls-dir /tmp/tls \
        --tls-name db.example.com social

It prints:

    AmoebaGraph Gremlin Server listening on 0.0.0.0:8182 (TLS), database social
    Certificate SHA-256 fingerprint: 3F:A1:...
    Self-signed certificate: /tmp/tls/cert.pem

Copy `cert.pem` to the clients, which trust it explicitly, and check its fingerprint
(`openssl x509 -in cert.pem -noout -fingerprint -sha256`). The certificate names `localhost`, `127.0.0.1`, `::1`, the
`--host` address (unless `0.0.0.0` or `::`), the machine's name and its interfaces' addresses, and each `--tls-name`.
The key, `key.pem`, is readable by its owner only. Later starts reuse the pair as it is, whatever the names given;
delete both files to generate a new one. Several `serve` processes on one machine may share the directory.

With a certificate of your own, such as Let's Encrypt's:

    LE=/etc/letsencrypt/live/db.example.com
    ./amoebagraph-gremlin serve --host 0.0.0.0 \
        --tls-cert $LE/fullchain.pem --tls-key $LE/privkey.pem social

The files are read once, at start (the user running `serve` must be able to read the key): a renewed certificate
takes effect when `serve` restarts. Let certbot restart it after each renewal, for instance with a systemd unit
`amoebagraph-serve`:

    certbot renew --deploy-hook 'systemctl restart amoebagraph-serve'

Clients connect with `wss://`, trust the certificate (a certificate from a public authority needs nothing more), and
log in. A wrong password and an unknown user are refused alike; a client with no credentials is refused too.

Java, trusting `cert.pem`:

```java
import io.netty.handler.ssl.SslContextBuilder;
import java.io.File;

Cluster cluster = Cluster.build("db.example.com").port(8182)
    .enableSsl(true)
    .sslContext(SslContextBuilder.forClient().trustManager(new File("cert.pem")).build())
    .credentials("alice", password)
    .create();
GraphTraversalSource g = traversal().with(DriverRemoteConnection.using(cluster, "g"));
```

With a Let's Encrypt certificate, `.enableSsl(true).credentials("alice", password)` is enough.

Python, trusting `cert.pem`:

```python
import ssl
from gremlin_python.driver.aiohttp.transport import AiohttpTransport
from gremlin_python.driver.driver_remote_connection import DriverRemoteConnection
from gremlin_python.process.anonymous_traversal import traversal

context = ssl.create_default_context(cafile='cert.pem')
connection = DriverRemoteConnection('wss://db.example.com:8182/gremlin', 'g',
                                    username='alice', password=password,
                                    transport_factory=lambda: AiohttpTransport(ssl_options=context))
g = traversal().with_(connection)
```

With a Let's Encrypt certificate, leave out `transport_factory`.
