// AmoebaGraph and Aspen are not published to a public repository yet: run "sbt publishLocal" in a checkout of each,
// and again after every change to either that should be seen here
val aspenVersion = "0.6-SNAPSHOT"
val amoebagraphVersion = "0.1-SNAPSHOT"
val tinkerpopVersion = "3.8.2"

lazy val root = (project in file(".")).
  settings(

    name         := "amoebagraph-tinkerpop",
    version      := "0.1-SNAPSHOT",
    scalaVersion := "3.7.3",
    organization := "io.github.aspen-ddp",
    homepage     := Some(url("https://github.com/aspen-ddp/amoebagraph-tinkerpop")),

    scalacOptions ++= Seq("-feature", "-deprecation"),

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
    ),

    // TinkerPop's suites and Netty prefer a clean JVM
    Test / fork := true,
    // The JDK's warnings at startup: native access (zstd-jni, Netty) and sun.misc.Unsafe (Scala's lazy vals)
    Test / javaOptions ++= Seq("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow"),

    Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-W", "10", "5"),
    // Aspen's builds silence its logging with a Tests.Setup of TestLoggingConfig. A forked test JVM runs no Tests.Setup
    // (sbt runs it in its own JVM), so BlockingAspen, which every Aspen in the tests comes from, does it instead
  )
