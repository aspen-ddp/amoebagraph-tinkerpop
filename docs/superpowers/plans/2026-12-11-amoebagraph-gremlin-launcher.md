# amoebagraph-gremlin Launcher Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A checked-in `./amoebagraph-gremlin` script that runs `cmdline.Main` without `sbt run`.

**Architecture:** A bash launcher adapted from `../amoebafs/amoebafs`: sbt's runtime classpath cached under `target/`,
java exec'd from the invocation directory. The program's name in `Main` becomes `amoebagraph-gremlin`.

**Tech Stack:** bash, sbt, Scala 3 (scopt through Aspen's `CommandLineProgram`).

**Spec:** `docs/superpowers/specs/2026-12-11-amoebagraph-gremlin-launcher-design.md`

## Global Constraints

- Script at repo root, executable, no machine-specific paths; cache file `target/amoebagraph-gremlin-classpath`
- Main class `io.github.aspen_ddp.amoebagraph_tinkerpop.cmdline.Main`
- JVM flags: `--enable-native-access=ALL-UNNAMED`, plus `--sun-misc-unsafe-memory-access=allow` only when the java run
  is JDK 23 or later
- Project, artifact and package names unchanged

## Review Focus

- Invoked through a symlink on the PATH from another directory: finds the checkout, relative paths resolve against the
  caller's cwd
- After `sbt clean` or a `publishLocal` of Aspen or AmoebaGraph: classpath regenerated, not a stale one used
- A failing command (bad arguments): the script exits non-zero
- JDK 22: the 23-only flag is not passed (an unknown flag stops the JVM)
- sbt export failing: no truncated cache left behind

---

### Task 1: Launcher, program rename, docs

**Files:**
- Create: `amoebagraph-gremlin`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/cmdline/Main.scala:23-24`,
  `cmdline/TinkerpopArgs.scala:6`, `README.md`, `docs/Design.md` (line ~468 and the `sbt run` mentions ~512, ~674),
  `CLAUDE.md` (overview and Development Rules)

- [ ] **Step 1:** Copy `../amoebafs/amoebafs`; set `program=amoebagraph-gremlin`, the main class above, cache
  `target/amoebagraph-gremlin-classpath`; extend `needs_refresh` to check the AmoebaGraph jar
  (`/amoebagraph_3[^/]*\.jar$`) as it does Aspen's; compute the JDK feature version from `"$JAVA_BIN" -version` and add
  the 23+ flag. `chmod +x`.
- [ ] **Step 2:** `Main` program name and doc comments → `amoebagraph-gremlin`.
- [ ] **Step 3:** Verify: `sbt compile`, then `./amoebagraph-gremlin --help` prints usage naming `amoebagraph-gremlin`
  with `serve` and `list`; from the scratchpad, through a symlink, `amoebagraph-gremlin list missing.yaml` reports the
  relative file (proves cwd); a bad-argument run gives `$? != 0`; `touch build.sbt` then a run prints the regenerating
  message.
- [ ] **Step 4:** Docs: README "Serving a database" and examples use `./amoebagraph-gremlin serve …`; Design.md's
  `serve` section names the launcher and its classpath cache; CLAUDE.md mentions the launcher.
- [ ] **Step 5:** `sbt test` passes (BoundarySuite and the rest); commit.
