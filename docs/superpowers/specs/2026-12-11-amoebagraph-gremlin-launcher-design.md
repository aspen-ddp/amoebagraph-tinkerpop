# The `amoebagraph-gremlin` launcher

**Why.** Serving a database meant `sbt 'run serve …'`: an sbt startup on every run, and relative paths resolved
against the checkout rather than where the command was typed.

**Goal.** A checked-in `amoebagraph-gremlin` script at the repository root, run as
`./amoebagraph-gremlin serve <config> <database>` (or linked onto the PATH), like AmoebaFS's `amoebafs`.
Non-goals: a packaged distribution (fat jar, native packager), changes to `serve`'s options.

## Approaches

- **Launcher script over a cached sbt classpath (chosen).** AmoebaFS's proven pattern: no build plugin, no rebuild
  after each change beyond `sbt compile`, no machine-specific paths.
- Fat jar (sbt-assembly): a slow assembly after every change, and Netty's duplicate-file merging to configure.
- sbt-native-packager: a plugin and a staging step for no gain over the script.

## Design

- `amoebagraph-gremlin` is `amoebafs` adapted: resolves its own symlinks to find the checkout, caches
  `runtime:fullClasspath` in `target/amoebagraph-gremlin-classpath`, refreshed when the cache is missing, a build
  file is newer, the classes directory is gone (`sbt clean`), or the Aspen or AmoebaGraph jar is missing or newer than
  the cache (`publishLocal`). `ASPEN_COMPILE=1` runs `sbt compile` first. Java runs in the invocation directory, so
  relative paths mean what was typed, and the exit status is the program's.
- JVM flags: those of `build.sbt`'s `quietJdkFlags`, `--sun-misc-unsafe-memory-access=allow` only on JDK 23 and later
  (the launcher reads the version of the java it runs).
- The program is renamed `amoebagraph-gremlin` in `Main` (usage text). The project, artifact and package names stay.
- README, `docs/Design.md` and `CLAUDE.md` describe the launcher instead of `sbt run` for serving.
