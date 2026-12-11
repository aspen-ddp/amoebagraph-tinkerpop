// AmoebaGraph and Aspen are not published to a public repository yet: run "sbt publishLocal" in a checkout of each,
// and again after every change to either that should be seen here
val aspenVersion = "0.6-SNAPSHOT"
val amoebagraphVersion = "0.1-SNAPSHOT"
val tinkerpopVersion = "3.8.2"
// Aspen's Netty. Gremlin Server and its driver bring 4.1 (through netty-all); every module is forced to this one
val nettyVersion = "4.2.19.Final"
// The flags that silence the JDK's warnings at startup: native access (zstd-jni, Netty) and sun.misc.Unsafe (Scala's
// lazy vals). The forked JVMs are the JDK sbt runs on (no javaHome is set). --sun-misc-unsafe-memory-access exists
// from JDK 23 only, and an unknown flag stops the JVM: left out on JDK 22, the oldest Aspen runs on
val quietJdkFlags = Seq("--enable-native-access=ALL-UNNAMED") ++
  (if (java.lang.Runtime.version().feature() >= 23) Seq("--sun-misc-unsafe-memory-access=allow") else Nil)

lazy val root = (project in file(".")).
  settings(

    name         := "amoebagraph-tinkerpop",
    version      := "0.1-SNAPSHOT",
    scalaVersion := "3.7.3",
    organization := "io.github.aspen-ddp",
    homepage     := Some(url("https://github.com/aspen-ddp/amoebagraph-tinkerpop")),

    scalacOptions ++= Seq("-feature", "-deprecation"),
    // No forwarders for the Java default methods a class inherits (Scala 3 makes them by default). A forwarder makes
    // the class list the default's interface (Property, Element) before the one it extends (VertexProperty), and
    // Jackson, choosing a GraphSON serializer by the first interface it knows, then writes a vertex property as a
    // plain property: no id, no label
    scalacOptions += "-Xmixin-force-forwarders:false",

    // scaffeine, scribe, scopt, os-lib and the like come with Aspen, in the versions it uses
    libraryDependencies ++= Seq(
      // The test parts have the fixtures that run a whole Aspen system in memory (GraphTestSuite, TestNetwork)
      "io.github.aspen-ddp"  %% "amoebagraph"         % amoebagraphVersion % "compile->compile;test->test",
      "io.github.aspen-ddp"  %% "aspen"               % aspenVersion % "compile->compile;test->test",
      "org.apache.tinkerpop" %  "gremlin-core"        % tinkerpopVersion,
      "org.apache.tinkerpop" %  "gremlin-server"      % tinkerpopVersion,
      "org.apache.tinkerpop" %  "gremlin-test"        % tinkerpopVersion % "test",
      "org.apache.tinkerpop" %  "gremlin-driver"      % tinkerpopVersion % "test",
      "org.apache.tinkerpop" %  "tinkergraph-gremlin" % tinkerpopVersion % "test",
      "org.scalatest"        %% "scalatest"           % "3.2.18" % "test",
      // TinkerPop's provider suites are JUnit 4 runners
      "com.github.sbt"       %  "junit-interface"     % "0.13.3" % "test",
      // The process feature tests are Cucumber (JUnit 4, cucumber-junit, which gremlin-test brings) with
      // cucumber-guice, whose Guice gremlin-test leaves to the provider (TinkerPop's guice.version)
      "com.google.inject"    %  "guice"               % "4.2.3" % "test",
    ),

    // One Netty: every module Gremlin Server's netty-all pulls in, at Aspen's version. Left alone, 4.1's netty-codec
    // repeats classes of 4.2's netty-codec-base, and which copy loads would depend on the class path's order.
    // dependencyOverrides are not published in the POM: an application depending on this jar repeats them (README,
    // "Embedded use")
    dependencyOverrides ++= Seq(
      "netty-all", "netty-common", "netty-buffer", "netty-transport", "netty-handler", "netty-resolver",
      "netty-codec", "netty-codec-base", "netty-codec-dns", "netty-codec-haproxy", "netty-codec-http",
      "netty-codec-http2", "netty-codec-memcache", "netty-codec-mqtt", "netty-codec-redis", "netty-codec-smtp",
      "netty-codec-socks", "netty-codec-stomp", "netty-codec-xml", "netty-handler-proxy", "netty-handler-ssl-ocsp",
      "netty-resolver-dns", "netty-resolver-dns-classes-macos", "netty-resolver-dns-native-macos",
      "netty-transport-classes-epoll", "netty-transport-classes-kqueue", "netty-transport-native-epoll",
      "netty-transport-native-kqueue", "netty-transport-native-unix-common", "netty-transport-rxtx",
      "netty-transport-sctp", "netty-transport-udt",
    ).map("io.netty" % _ % nettyVersion),
    // Aspen's SnakeYAML. gremlin-core brings 2.0, which would evict Aspen's 1.25 and lacks the SafeConstructor()
    // Aspen reads every YAML file with: no client config would load. 2.0's API is needed only by YAML-file loaders
    // this project never calls (Gremlin Server's Settings.read, commons-configuration's YAMLConfiguration, Groovy's
    // sandbox settings). Not in the POM either: an application repeats it. Revisit if Aspen moves to SnakeYAML 2.x
    dependencyOverrides += "org.yaml" % "snakeyaml" % "1.25",

    // The program (sbt 'run serve ...') runs in a JVM of its own: it ends with System.exit, and serve never returns
    Compile / run / fork := true,
    Compile / run / javaOptions ++= quietJdkFlags,
    Compile / run / outputStrategy := Some(StdoutOutput),
    Compile / run / connectInput := true,

    // TinkerPop's suites and Netty prefer a clean JVM
    Test / fork := true,
    Test / javaOptions ++= quietJdkFlags,
    // TinkerPop's suites load their graph data with Gryo, whose Kryo reflects into the JDK's classes: the openings
    // TinkerPop's own build gives its tests on JDK 17 and later (its jdk17JvmArgs)
    Test / javaOptions ++= Seq(
      "java.io", "java.nio", "sun.nio.cs", "java.lang", "java.lang.invoke", "java.lang.reflect", "java.util",
      "java.util.concurrent", "java.util.concurrent.atomic", "java.net",
    ).map(p => s"--add-opens=java.base/$p=ALL-UNNAMED"),

    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-W", "10", "5"),
    // Aspen's builds silence its logging with a Tests.Setup of TestLoggingConfig. A forked test JVM runs no Tests.Setup
    // (sbt runs it in its own JVM), so BlockingAspen, which every Aspen in the tests comes from, does it instead
  )
