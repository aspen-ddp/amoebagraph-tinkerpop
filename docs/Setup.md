# Setting up amoebagraph-tinkerpop

This guide takes you from an empty machine to a running Gremlin Server over an AmoebaGraph database. It builds three
projects from source, starts a one-host Aspen system that keeps three copies of everything, creates a database, and
serves it. Each step links to the project's own documentation for the details it leaves out.

| Project | What it is | Its role here |
|---|---|---|
| [Aspen](https://github.com/aspen-ddp/aspen) | A distributed, transactional object store | Stores the data. Runs as one or more host processes |
| [AmoebaGraph](https://github.com/aspen-ddp/amoebagraph) | A graph database library over Aspen | Lays out vertices, edges and indexes in Aspen objects. Its `amoebagraph` program creates databases |
| amoebagraph-tinkerpop (this project) | An Apache TinkerPop provider over AmoebaGraph | Runs Gremlin, embedded in a JVM application or through Gremlin Server (`amoebagraph-gremlin serve`) |

None of them is published to a public repository yet, so each is built from source and published to your machine's
local repository, in that order: AmoebaGraph builds against the Aspen you published, and this project against both.

## Contents

1. [For Java developers](#1-for-java-developers)
2. [The build environment](#2-the-build-environment)
3. [Building and publishing Aspen](#3-building-and-publishing-aspen)
4. [Building and publishing AmoebaGraph](#4-building-and-publishing-amoebagraph)
5. [Building amoebagraph-tinkerpop](#5-building-amoebagraph-tinkerpop)
6. [Running an Aspen host with 3-way replication](#6-running-an-aspen-host-with-3-way-replication)
7. [Creating a database](#7-creating-a-database)
8. [Serving the database](#8-serving-the-database)
9. [Updating](#9-updating)
10. [Troubleshooting](#10-troubleshooting)

## 1. For Java developers

All three projects are written in Scala 3, but you do not need to know Scala to build, run or use them. Scala compiles
to ordinary JVM bytecode: the results are jars that run on a standard JDK, and TinkerPop's API, which is what an
application uses, is plain Java.

The build tool is [sbt](https://www.scala-sbt.org/), which plays the part of Maven or Gradle. The commands this guide
uses:

| sbt | Maven equivalent | What it does |
|---|---|---|
| `sbt compile` | `mvn compile` | Compiles the main sources |
| `sbt test` | `mvn test` | Compiles and runs the tests |
| `sbt publishLocal` | `mvn install` | Builds the jars and installs them in the local Ivy repository, `~/.ivy2/local`, where the other projects' sbt builds find them |
| `sbt publishM2` | `mvn install` | The same, into the local Maven repository, `~/.m2/repository`, for Maven and Gradle builds |
| `sbt clean` | `mvn clean` | Deletes the build output in `target/` |

Each project's `build.sbt` is its `pom.xml`. sbt fetches the Scala compiler and the libraries a project names on its
first build, so that build takes several minutes and needs internet access; later ones are much faster. Running `sbt`
with no command starts an interactive shell in which `compile`, `test` and the rest run without sbt's startup time.

Scala libraries carry the Scala version in their artifact names: AmoebaGraph's jar is `amoebagraph_3`, for Scala 3.
A Maven or Gradle build depending on this project names it so:

```xml
<dependency>
  <groupId>io.github.aspen-ddp</groupId>
  <artifactId>amoebagraph-tinkerpop_3</artifactId>
  <version>0.1-SNAPSHOT</version>
</dependency>
```

That needs `sbt publishM2` (rather than, or as well as, `sbt publishLocal`) in all three checkouts, and the Netty
version overrides described in the README, "Embedded use". An application that only talks to `amoebagraph-gremlin
serve` through a TinkerPop driver needs none of this: it depends on TinkerPop's driver for its language alone.

## 2. The build environment

You need:

- **Linux or macOS.** The launcher scripts are `bash` scripts. (Windows is untested; WSL should work.)
- **A JDK, version 22 or later**, which Aspen requires: for instance [Eclipse Temurin](https://adoptium.net/) or your
  distribution's OpenJDK package. The launchers use `$JAVA_HOME/bin/java` when `JAVA_HOME` is set, else the `java`
  on the `PATH`, and sbt runs on the same JDK.
- **sbt**, any recent 1.x launcher: see [Installing sbt](https://www.scala-sbt.org/download/). Each project pins its
  own sbt version in `project/build.properties`, which the launcher downloads, so the installed version matters
  little. You do not need to install Scala itself.
- **git**.

Check them:

    java -version     # 22 or later
    sbt --version
    git --version

The steps below put the three checkouts side by side in `~/aspen-src`, keep the Aspen system's data in `~/aspen-data`,
and link the programs into `~/bin`. Any other directories work as well. Make `~/bin` part of your `PATH` if it is not
already:

    mkdir -p ~/aspen-src ~/aspen-data ~/bin
    export PATH="$HOME/bin:$PATH"     # and add this line to ~/.bashrc or ~/.zshrc

## 3. Building and publishing Aspen

    cd ~/aspen-src
    git clone https://github.com/aspen-ddp/aspen.git
    cd aspen
    git submodule update --init --recursive
    sbt publishLocal

The submodule is the Reed-Solomon erasure coding library Aspen builds with. `publishLocal` compiles Aspen and installs
its jar and its test fixtures, which AmoebaGraph's and this project's tests use to run a whole Aspen system in memory.

Aspen's `aspen` program, which bootstraps a system and runs its hosts, runs from the checkout through the `aspen`
script at its root. Link it into `~/bin`:

    ln -s ~/aspen-src/aspen/aspen ~/bin/aspen
    aspen --help

The script's first run asks sbt for the program's classpath and caches it in `target/`, which takes a moment. It
does not compile: after changing or updating Aspen's sources, run `sbt compile` (or `sbt publishLocal`) again.

More: Aspen's [README](https://github.com/aspen-ddp/aspen#readme) introduces it, and its
[Usage Guide](https://github.com/aspen-ddp/aspen/blob/main/docs/UsageGuide.md) and
[Architecture](https://github.com/aspen-ddp/aspen/blob/main/docs/Architecture.md) explain its model.

## 4. Building and publishing AmoebaGraph

    cd ~/aspen-src
    git clone https://github.com/aspen-ddp/amoebagraph.git
    cd amoebagraph
    sbt publishLocal

This installs AmoebaGraph's jar where this project's build finds it, and leaves a copy at
`target/scala-3.7.3/amoebagraph_3-0.1-SNAPSHOT.jar`, which section 6 installs into the Aspen host. (The directory
name follows the Scala version in AmoebaGraph's `build.sbt`, and the file name its version.)

AmoebaGraph's `amoebagraph` program creates databases and manages their users and property indexes. It runs from the
checkout through the `amoebagraph` script at its root. Link it into `~/bin`:

    ln -s ~/aspen-src/amoebagraph/amoebagraph ~/bin/amoebagraph
    amoebagraph --help

Like `aspen`, the script caches the program's classpath in `target/` on its first run, and renews it after a change
to the build, `sbt clean`, or `sbt publishLocal` of Aspen. It does not compile: run `sbt compile` (or
`sbt publishLocal`) after changing or updating AmoebaGraph's sources, or set `ASPEN_COMPILE=1` to have it do so on
every run.

More: AmoebaGraph's [README](https://github.com/aspen-ddp/amoebagraph#readme) describes the library and its
command line.

## 5. Building amoebagraph-tinkerpop

    cd ~/aspen-src
    git clone https://github.com/aspen-ddp/amoebagraph-tinkerpop.git
    cd amoebagraph-tinkerpop
    sbt compile

    ln -s ~/aspen-src/amoebagraph-tinkerpop/amoebagraph-gremlin ~/bin/amoebagraph-gremlin
    amoebagraph-gremlin --help

`amoebagraph-gremlin`, like `aspen`, caches its classpath in `target/` on its first run and renews it after a change
to the build, `sbt clean`, or `sbt publishLocal` of Aspen or AmoebaGraph. It does not compile: run `sbt compile` after
changing or updating the sources, or set `ASPEN_COMPILE=1` to have it do so on every run.

`sbt test` runs the test suites, TinkerPop's conformance suites among them. They take a while and need no Aspen system
of their own: each starts one in memory. To use this project from a JVM application, run `sbt publishLocal` (or
`sbt publishM2`, section 1) here as well.

## 6. Running an Aspen host with 3-way replication

An Aspen system starts as one host, created by `aspen bootstrap`. This one keeps every object of its first storage
pool, `aspen-bootstrap`, in three replicas:

    aspen bootstrap ~/aspen-data/bootstrap-host bootstrap-host 127.0.0.1 replication 2 3 3 \
        --output-client-config ~/aspen-data/aspen-client-config.yaml

The arguments:

| Argument | Value | Meaning |
|---|---|---|
| `<host-directory>` | `~/aspen-data/bootstrap-host` | The host's directory, created by the command: its config, its storage device, its logs |
| `<hostname>` | `bootstrap-host` | The host's name in the system; any name will do |
| `<address>` | `127.0.0.1` | The address clients and later hosts reach it at. Use the machine's network address if other machines will connect: `127.0.0.1` (with a warning) limits the system to this machine |
| `<ida-type>` | `replication` | Full copies, rather than erasure coding (`reed-solomon`) |
| `<read-threshold>` | `2` | Replicas a read needs |
| `<write-threshold>` | `3` | Replicas a write needs |
| `<width>` | `3` | Replicas of each object |

`--output-client-config` names the **client config** to write: what every client program (`amoebagraph`,
`amoebagraph-gremlin`, an embedding application) uses to find and join this system. It holds the client's private
key, so treat it as a secret; it is written readable by its owner only. Aspen's
[Operation guide](https://github.com/aspen-ddp/aspen/blob/main/docs/Operation.md) explains bootstrapping, the client
config, and how to choose thresholds; its [IDA](https://github.com/aspen-ddp/aspen/blob/main/docs/IDA.md) page covers
replication and erasure coding.

A single host keeps all three replicas on its one storage device, so they protect against little until the system
grows. Adding hosts and storage devices ("Adding a Host" and "Adding a Storage Device" in the Operation guide) lets
Aspen move replicas onto them, at most one per device and host when there are enough, while the system runs.

**Install AmoebaGraph's jar in the host.** Hosts run some of AmoebaGraph's work themselves: the removal of large
vertices and the building and dropping of property indexes run as Aspen tasks on the hosts, and its property tree
writes finish there. Every host must therefore load AmoebaGraph's jar. Jars go in a directory per version under the
host's `jars/` directory, with a `latest` link to the current one:

    JARS=~/aspen-data/bootstrap-host/jars
    mkdir -p $JARS/amoebagraph-0.1-SNAPSHOT
    cp ~/aspen-src/amoebagraph/target/scala-3.7.3/amoebagraph_3-0.1-SNAPSHOT.jar $JARS/amoebagraph-0.1-SNAPSHOT/
    ln -sfn amoebagraph-0.1-SNAPSHOT $JARS/latest

AmoebaGraph needs no library that Aspen does not already have, so its jar is all the directory needs. This project
adds no Aspen types of its own: hosts do not load it.

**Run the host:**

    aspen host ~/aspen-data/bootstrap-host --load-jars=latest

It runs in the foreground, logging to the terminal and to `logs/host.log` in the host directory, until it is killed:
leave it running in a terminal of its own, or under a service manager such as systemd. Aspen is crash-only: there is no
clean shutdown, and none is needed. Stop the host with Ctrl-C or `kill`, and start it again with the same command;
nothing committed is lost. A host that cannot load the jars refuses to start and says why. See "Running a Host" and
"Hosts and your application's code" in the Operation guide.

## 7. Creating a database

amoebagraph-tinkerpop opens and serves existing databases only, so that a mistyped name fails rather than serving an
empty new database. Create one with AmoebaGraph's program, in another terminal, while the host runs:

    export ASPEN_CLIENT_CONFIG=~/aspen-data/aspen-client-config.yaml
    amoebagraph create social aspen-bootstrap
    amoebagraph list

`social` is the new database's name, and `aspen-bootstrap` the storage pool to keep it in: the only one a new system
has. `list` shows the databases and their ids.

Both `amoebagraph` and `amoebagraph-gremlin` find the client config the way Aspen's own programs do: `--config <file>`
or `--system <name>`, else the `ASPEN_CLIENT_CONFIG` or `ASPEN_SYSTEM` environment variable, else
`aspen-client-config.yaml` in the current directory or a parent ("Selecting a system" in the Operation guide). The
rest of this guide and the README's examples assume `ASPEN_CLIENT_CONFIG` is set as above.

The `aspen-bootstrap` pool also holds Aspen's own metadata. A longer-lived system creates pools of its own for its
data ("Creating a Storage Pool" in the Operation guide) and names them here: `amoebagraph create` takes the name or
UUID of a pool or allocation group, and `--index <allocator>` and `--node <allocator>` place the database's index trees
and its vertices, edges and properties apart. Options also set the database's size limits, which are fixed at
creation. AmoebaGraph's README, "Command line", lists them, and the commands for users and property indexes.

## 8. Serving the database

    amoebagraph-gremlin serve social

It prints `AmoebaGraph Gremlin Server listening on 127.0.0.1:8182, database social` when ready. TinkerPop's drivers
connect to `ws://127.0.0.1:8182/gremlin` with the traversal source `g`; see the
[TinkerPop documentation](https://tinkerpop.apache.org/docs/current/reference/#gremlin-drivers-variants) for drivers
in Java, Python, JavaScript, .NET and Go, and this project's README for examples in Java and Python.

Served this way, the server is open: no TLS and no logins, which is allowed only on a loopback address and for a
database with no users. To accept connections from other machines, add a user to the database and serve it with TLS:
see "Securing the server" in the README. Its "Serving a database" section lists `serve`'s options, and "Embedded use"
shows how a JVM application opens the database in its own process instead.

## 9. Updating

When updating, rebuild in dependency order: Aspen, then AmoebaGraph, then this project.

    cd ~/aspen-src/aspen && git pull && git submodule update --init --recursive && sbt publishLocal
    cd ~/aspen-src/amoebagraph && git pull && sbt publishLocal
    cd ~/aspen-src/amoebagraph-tinkerpop && git pull && sbt compile

Then install the new AmoebaGraph jar in every host (a new version directory, with `latest` pointed at it, as in
section 6) and restart the hosts and any running `amoebagraph-gremlin serve`. Hosts read their jars only at startup.

A new Aspen version may not read a system bootstrapped by an earlier one; its README and Operation guide say when a
fresh bootstrap is required.

## 10. Troubleshooting

| Symptom | Cause and fix |
|---|---|
| A command waits without end, or `No cached hosts could be reached` | The host is not running, or not reachable at the address in the client config. Start it (section 6). Reads wait for as long as it takes when too few replicas are online |
| `QUIC UDP socket buffers are smaller than the 16777216 bytes requested` | A warning: Linux limits UDP socket buffers. Raise them with `sudo sysctl -w net.core.rmem_max=16777216 net.core.wmem_max=16777216` (and in `/etc/sysctl.d/` to keep it) |
| Slow or refused transactions across machines | Aspen compares clients' and hosts' clocks: synchronize every machine with NTP ("Networking" in the Operation guide) |
| `aspen`, `amoebagraph` or `amoebagraph-gremlin` runs old code | The launchers do not compile: run `sbt compile` in that checkout, or set `ASPEN_COMPILE=1` |
| `Error: database 'social' not found` | No database of that name: `amoebagraph list` shows them (section 7) |
| `serve --host 0.0.0.0` is refused | Only a loopback address may be served without TLS: see "Securing the server" in the README |
| The host refuses to start, naming a jar | The `--load-jars` directory is missing, empty, or holds a jar that cannot be loaded: check section 6's steps |
| sbt cannot resolve `io.github.aspen-ddp` artifacts | Aspen or AmoebaGraph was not published: run `sbt publishLocal` in its checkout (sections 3 and 4) |
