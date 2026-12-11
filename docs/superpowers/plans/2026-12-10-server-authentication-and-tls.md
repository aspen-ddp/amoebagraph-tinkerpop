# Server Authentication and TLS Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `amoebagraph-tinkerpop serve` can be exposed to remote clients, with TLS and username/password logins checked
against users stored in the database's root.

**Architecture:** AmoebaGraph (`../amoebagraph`) gains a per-database user store: a KeyValue TKVL hosted under a new
`users` key of the database root, PBKDF2 password hashes, a public API on `GraphDatabase`, and `amoebagraph` commands.
The server (this repository) gains TLS, from supplied PEM files or a self-signed certificate kept in a directory, and a
Gremlin `Authenticator` checking an in-memory snapshot of the users, refreshed in the background.

**Tech Stack:** Scala 3, Aspen (TKVL, transactions), protobuf (ScalaPB), JDK PBKDF2, BouncyCastle and Aspen's `Pem`
and `SecretFile` (which come with Aspen), Netty `SslContext`, Gremlin Server 3.8.2, scopt via Aspen's command line
toolkit, ScalaTest.

**Spec:** `docs/superpowers/specs/2026-12-10-server-authentication-and-tls-design.md` (this repository). Read it
first; this plan settles only what it leaves to the builder.

## Global Constraints

- Tasks 1 to 3 are in `/home/rakis/devel/amoebagraph`, tasks 4 to 6 in `/home/rakis/devel/amoebagraph-tinkerpop`.
  Read each repository's `CLAUDE.md` before its first task, and Aspen's root `CLAUDE.md`, `client/CLAUDE.md` and
  `client/tkvl/CLAUDE.md` before task 2.
- After task 3, run `sbt publishLocal` in `../amoebagraph` before task 4.
- Every Aspen transaction updates each object at most once, contains a pin, and stores the pointer of every object it
  allocates.
- Nothing goes in a package under `io.github.aspen_ddp.aspen`. Tinkerpop code must not use AmoebaGraph's `impl`.
  `AspenBoundarySuite` and `BoundarySuite` enforce both.
- Never block on `client.clientContext`, and never do Aspen I/O or a PBKDF2 hash on a Netty event loop.
- Hashing: `PBKDF2WithHmacSHA256`, 600 000 iterations, a 16-byte random salt and a 32-byte hash, compared with
  `MessageDigest.isEqual`.
- User names are 1 to `min(256, config.propertyKeyLimit)` bytes of UTF-8, with no control characters, compared
  case-sensitively. Passwords are 1 to 1024 bytes of UTF-8, with no normalisation.
- The users refresh every 10 seconds (`GremlinService.Options.userRefresh`). TLS is 1.2 and 1.3 only. Self-signed
  certificates are EC P-256, valid for 10 years, with subject `CN=AmoebaGraph Gremlin Server`.
- **Deviation from the spec, decided here:** Aspen's toolkit has single-word commands, so the spec's `user add` / `user
  remove` / `user list` are `add-user`, `remove-user` and `list-users`. Every message and document uses these names.
- Each task updates the `docs/Design.md` of its own repository (and `README.md` where it changes how a user runs
  things) in its own commit.
- Commit messages end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

## Review Focus

1. **A Let's Encrypt `fullchain.pem`** (leaf followed by an intermediate) must serve the whole chain, so a client
   trusting only the root connects. Test in task 4.
2. **An RSA PKCS#8 key** (certbot's default before 2.0) works as well as EC. Test in task 4.
3. **A non-ASCII user name** (`"zoë"`) added by `putUser` logs in through the driver. Test in task 5.
4. **Aspen unreachable during a refresh.** The authenticator keeps the last snapshot and logins keep working. Test in
   task 5.
5. **A `--tls-dir` that is an existing regular file** fails `serve` with a one-line `Error: TLS:` message, not a stack
   trace. Test in task 6.

---

### Task 1: Password hashing and the stored credential (AmoebaGraph)

**Files:**
- Modify: `src/main/protobuf/amoebagraph.proto` (add `message UserCredential`)
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph/impl/users/Credential.scala`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph/error/InvalidUser.scala`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph/impl/users/CredentialSuite.scala`

**Interfaces:**
- Produces:
  - `message UserCredential { string algorithm = 1; uint32 iterations = 2; bytes salt = 3; bytes hash = 4; }`
  - `class error.InvalidUser(message: String) extends Exception(message)`
  - `final case class impl.users.Credential(algorithm: String, iterations: Int, salt: ByteString, hash: ByteString)`
    with `def encode(): Array[Byte]` and `def verify(password: String): Boolean`. `verify` returns false, without
    hashing, for an unknown algorithm or a password over `MaxPasswordBytes`.
  - `object Credential`:
    - `val Algorithm = "PBKDF2WithHmacSHA256"`, `Iterations = 600_000`, `SaltBytes = 16`, `HashBytes = 32`,
      `MaxNameBytes = 256`, `MaxPasswordBytes = 1024`
    - `def create(password: String, iterations: Int = Iterations): Credential`
    - `def decode(bytes: Array[Byte]): Credential`
    - `def nameKey(name: String, keyLimit: Int): Either[InvalidUser, Key]`
    - `def checkPassword(password: String): Either[InvalidUser, Unit]`

- [ ] **Step 1: Write the failing tests** in `CredentialSuite` (AnyFunSuite). Tests pass `iterations = 1000` to stay
  fast, except one test that checks the default:
  - `create(pw).iterations shouldBe 600_000`; `algorithm shouldBe "PBKDF2WithHmacSHA256"`; salt has 16 bytes; hash has
    32 bytes.
  - Round trip: `Credential.decode(c.encode()) shouldBe c`; `c.verify("right") shouldBe true`;
    `c.verify("wrong") shouldBe false`.
  - Two `create("same")` calls have different salts and hashes.
  - `verify` of a 1025-byte password is false, and so is a credential with algorithm `"md5"`.
  - `nameKey("", 16384)`, a 257-byte name, a name with `'\n'`, and a 6-byte name under `keyLimit = 5` are all `Left`.
    `nameKey("zoë", 16384)` is `Right(Key("zoë".getBytes(UTF_8)))`.
  - `checkPassword("")` and a 1025-byte password are `Left`; a 1024-byte password is `Right(())`.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *CredentialSuite'`. Expected: compilation fails,
  since `Credential` is not defined.
- [ ] **Step 3: Implement** the message, `InvalidUser` and `Credential`, using `SecretKeyFactory` with
  `PBEKeySpec(password.toCharArray, salt, iterations, 256)` and a `SecureRandom` salt.
- [ ] **Step 4: Run the tests to verify they pass.** Run `sbt 'testOnly *CredentialSuite'`. Expected: all pass.
- [ ] **Step 5: Commit:** `git add -A src && git commit -m "Users: password credentials"`

### Task 2: The user store on the database root (AmoebaGraph)

**Files:**
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph/impl/DatabaseRoot.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph/GraphDatabase.scala`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph/impl/users/UserStore.scala`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph/UserSnapshot.scala`
- Modify: `docs/Design.md`, and `CLAUDE.md`'s layout table (`impl/users`)
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph/UserStoreSuite.scala` (a `GraphTestSuite`)

**Interfaces:**
- Consumes: `Credential`, `InvalidUser` (task 1)
- Produces:
  - `DatabaseRoot` gains a last field, `users: Option[KeyValueObjectPointer]`, and `val UsersKey = Key("users")`.
    `content` includes the key only when it is `Some`, and `decode` reads it as optional.
  - `GraphDatabase` gains the constructor parameter `private[amoebagraph] val rootPointer: KeyValueObjectPointer`.
    `create` and `loadByUuid` supply it.
  - `final class UserSnapshot private[amoebagraph](credentials: Map[String, impl.users.Credential])`, with
    `def names: List[String]` (sorted), `def isEmpty: Boolean` and `def check(name: String, password: String): Boolean`.
    `check` does no I/O. It is false for an absent name, and for a name or password `Credential` would refuse.
  - On `GraphDatabase`:
    - `def putUser(name: String, password: String): Future[Unit]`
    - `def removeUser(name: String): Future[Boolean]`
    - `def listUsers(): Future[List[String]]`
    - `def users(): Future[UserSnapshot]`
    - `def checkUser(name: String, password: String): Future[Boolean]`

    `putUser` fails `InvalidUser` before any I/O. `users()` of a database with no `users` key is an empty snapshot.

- [ ] **Step 1: Write the failing tests** in `UserStoreSuite`. Use `newDatabase()`; call `waitForTransactionsToComplete()`
  between a write and the read that must see it, as other suites do.
  - A new database has `listUsers() == Nil` and `users().isEmpty`, and its root has no `users` key (read `rootPointer`
    directly).
  - After `putUser("alice", "pw1")`, the root has `users` and `listUsers() == List("alice")`. `checkUser("alice",
    "pw1")` is true; `checkUser("alice", "x")` and `checkUser("bob", "pw1")` are false.
  - After `putUser("alice", "pw2")` replaces the password, "pw1" fails and "pw2" passes, and the database reloaded with
    `GraphDatabase.load` sees the same.
  - `putUser("bob", ...)` makes `users().names == List("alice", "bob")`. `removeUser("bob")` is true, a second
    `removeUser("bob")` is false, and after `removeUser("alice")` the root keeps `users` and `listUsers() == Nil`.
  - Two first adds racing (`Future.sequence` of `putUser("a", ..)` and `putUser("b", ..)` on two loaded instances) both
    succeed, and `listUsers() == List("a", "b")`.
  - A root without `users`, written as an older database's would be, decodes with `users == None` (a `DatabaseRoot`
    round trip of `content`).
  - `putUser("", "pw")` fails `InvalidUser`, and so does a 1025-byte password.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *UserStoreSuite'`. Expected: compilation fails.
- [ ] **Step 3: Implement `UserStore`** (`impl/users`). Every operation reads the root afresh, since the `users` key may
  appear at any time.
  - **The users tree:** `KVObjectRootManager(client, Indexes.RootKey, host)`, the same as the index trees.
  - **First add,** when the root has no `users` key: one `client.transact` that allocates the host with
    `Indexes.newHost(client, db.indexAllocator, db.limits.indexNodeSize, Map(nameKey -> Value(cred.encode())))` and
    updates the root at its revision as read (the pin), inserting `UsersKey -> host`.
  - **Every other add:** `tree.prepareSetPinned(key, value, PutRequirement.Checked)`.
  - **Remove:** `deleteIfPresent(key, None, List(KeyRevision on the key as read))`, which is the pin. When the key is
    absent, the result is `false` and nothing is committed.
  - **Retries:** retry an aborted transaction (`TransactionAborted`) up to 5 times with `CommitLoop.defaultBackoff`.
    Each retry re-reads the root, so a lost first add becomes a plain insert.
  - **Delegation:** `GraphDatabase`'s five methods delegate to `UserStore`.
- [ ] **Step 4: Run the tests to verify they pass.** Run `sbt 'testOnly *UserStoreSuite' 'testOnly *AspenBoundarySuite'`.
  Expected: all pass.
- [ ] **Step 5: Document.** In `docs/Design.md`, describe the `users` key, the record, the hashing, the API and what
  happens on concurrent changes. Add `impl/users` to `CLAUDE.md`'s layout table.
- [ ] **Step 6: Run the whole suite.** Run `sbt test`. Expected: `All tests passed.`
- [ ] **Step 7: Commit:** `git add -A && git commit -m "Users: a store per database under the root's users key"`

### Task 3: The `add-user`, `remove-user` and `list-users` commands (AmoebaGraph)

**Files:**
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph/cmdline/{Main.scala,AmoebagraphArgs.scala}`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph/cmdline/PasswordInput.scala`
- Modify: `README.md`, `docs/Design.md`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph/cmdline/{MainSuite.scala,PasswordInputSuite.scala}`

**Interfaces:**
- Consumes: the `GraphDatabase` user API (task 2)
- Produces:
  - `AmoebagraphArgs.user: String = ""`.
  - Commands, in this order, after `sweep-tombstones`:
    - `add-user <client-config-file> <database> <user>`
    - `remove-user <client-config-file> <database> <user>`
    - `list-users <client-config-file> <database>`
  - `object PasswordInput` with `def read(console: Option[String => Option[Array[Char]]], line: () => Option[String]):
    Either[String, String]`.
    - **With a console:** it prompts `Password: ` and then `Repeat password: `, and returns `Left("passwords do not
      match")` when they differ.
    - **Without one:** it reads one line.
    - An empty or absent password gives `Left("no password given")`.
    - `Main` passes `Option(System.console()).map(c => p => Option(c.readPassword(p)))` and `stdin.readLine`.

- [ ] **Step 1: Write the failing tests.**
  - `MainSuite`: `Main.Commands.map(_.name) shouldBe List("create", "list", "sweep-tombstones", "add-user",
    "remove-user", "list-users")`. `add-user g alice` parses to `name == "g"` and `user == "alice"`. `add-user g` and
    `list-users` alone do not parse. `add-user g alice pw` does not parse: there is no password argument.
  - `PasswordInputSuite`: matching console entries give `Right("pw")`; differing ones give
    `Left("passwords do not match")`; no console and the line `"pw"` gives `Right("pw")`; no console and no line gives
    `Left("no password given")`; a console returning `None` gives `Left("no password given")`.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *MainSuite *PasswordInputSuite'`. Expected: they
  fail.
- [ ] **Step 3: Implement.** Each command loads the database the way `sweep-tombstones` does, then reports through
  `awaitAndReport`.
  - **`add-user`** prints `User '<user>' saved; a running server sees it within 10 seconds`.
  - **`remove-user`** prints `User '<user>' removed`, or `Error: no user '<user>'` with exit code 1.
  - **`list-users`** prints one name per line, or `No users`.
  - The help text of `add-user` says the password is read from the terminal, or from one line of standard input.
- [ ] **Step 4: Run the tests to verify they pass.** Run `sbt test`. Expected: `All tests passed.`
- [ ] **Step 5: Document** the commands in `README.md` and `docs/Design.md`.
- [ ] **Step 6: Commit and publish.** Run `git add -A && git commit -m "Commands: add-user, remove-user, list-users"`,
  then `sbt publishLocal`.

### Task 4: TLS contexts and self-signed certificates (tinkerpop)

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/ServerTls.scala`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/SelfSigned.scala`
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/ServerTlsSuite.scala`

**Interfaces:**
- Produces:
  - `enum TlsSetting { case Off; case Files(cert: os.Path, key: os.Path); case Directory(dir: os.Path, extraNames:
    List[String]) }` (in `ServerTls.scala`)
  - `final case class LoadedTls(context: io.netty.handler.ssl.SslContext, certificate: X509Certificate, generated:
    Option[os.Path])`. `generated` is the `cert.pem` path when the certificate came from a directory.
  - `class TlsError(message: String) extends Exception(message)`
  - `object ServerTls`:
    - `def load(setting: TlsSetting, host: String): LoadedTls`. It throws `TlsError` with a one-line message for
      `Off`, for missing or unreadable files, for a key that does not match the certificate, and for a directory path
      that is a file or holds only one of the two files.
    - `def fingerprint(cert: X509Certificate): String`: SHA-256 of the DER bytes, as uppercase hex pairs joined with
      `:`.
  - `object SelfSigned`:
    - `def ensure(dir: os.Path, host: String, extraNames: List[String]): (os.Path, os.Path)` returns `(cert.pem,
      key.pem)`, generating them only when both are absent.
    - `def subjectNames(host: String, extraNames: List[String]): (Set[String], Set[String])` returns `(dnsNames,
      ipAddresses)`, by the spec's SAN rule.

- [ ] **Step 1: Write the failing tests** in `ServerTlsSuite`. Generate keys and certificates with BouncyCastle in the
  test; Aspen's `CertificateAuthority.create` can serve as the CA.
  - **First `ensure`:** on a new temporary directory it creates `cert.pem` with mode `rw-r--r--`, `key.pem` with mode
    `rw-------`, and the directory with mode `rwx------`. The certificate's subject is `CN=AmoebaGraph Gremlin Server`,
    `basicConstraints` is not a CA, the EKU contains `serverAuth`, `notAfter` is 10 years ahead (± 1 day), and the SANs
    include `localhost`, `127.0.0.1`, `::1` and an `--tls-name` value `"db.example.com"`.
  - **Second `ensure`:** reuses the files, so the fingerprint is unchanged even with other `extraNames`.
  - **Wildcard host:** `subjectNames("0.0.0.0", Nil)` holds neither `0.0.0.0` nor `::`.
  - **Bad directories:** a directory holding only `key.pem`, and a directory path that is a regular file, each make
    `load(Directory(..))` throw `TlsError`.
  - **Supplied files:** `load(Files(..))` on a generated leaf-plus-intermediate chain and its EC key gives a context
    whose handshake (Netty client and server over an `EmbeddedChannel` pair, or a loopback `SSLSocket` to an
    `SslHandler`) presents 2 certificates (Review Focus 1).
  - **RSA:** an RSA 2048 PKCS#8 key and its certificate load (Review Focus 2).
  - **Mismatched key:** a key that does not match the certificate throws `TlsError` whose message contains `does not
    match`.
  - **Missing file:** `TlsError` whose message names the file.
  - **Fingerprint:** `fingerprint` matches `MessageDigest.getInstance("SHA-256")` over `getEncoded`, formatted as in
    the interface.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *ServerTlsSuite'`. Expected: compilation fails.
- [ ] **Step 3: Implement.**
  - **Contexts:** build them with `SslContextBuilder.forServer(keyFile, certFile).protocols("TLSv1.3", "TLSv1.2")`.
  - **Key match:** sign a fixed message with the private key and verify it with the certificate's public key
    (`SHA256withECDSA` or `SHA256withRSA`, chosen by key algorithm).
  - **Generation:** follow Aspen's `CertificateAuthority` builder. Write the files with Aspen's `Pem` and
    `SecretFile.write(.., createNew = true)` for the key, and `createNew` for the certificate too. When either write
    loses a race with `FileAlreadyExistsException`, read what is there instead.
- [ ] **Step 4: Run the tests to verify they pass.** Run `sbt 'testOnly *ServerTlsSuite' 'testOnly *BoundarySuite'`.
  Expected: all pass.
- [ ] **Step 5: Commit:** `git add -A src && git commit -m "serve: TLS contexts and self-signed certificates"`

### Task 5: The authenticator and the users snapshot (tinkerpop)

**Files:**
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/UserRefresh.scala`
- Create: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/AmoebaAuthenticator.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/GremlinService.scala`
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/GremlinLangOnly.scala` (the channelizer)
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/AuthenticationSuite.scala`

**Interfaces:**
- Consumes: `UserSnapshot`, `GraphDatabase.users()` and `putUser` (task 2); `LoadedTls` (task 4)
- Produces:
  - `final class UserRefresh(load: () => Future[UserSnapshot], first: UserSnapshot, interval: FiniteDuration)`, with
    `def current: UserSnapshot` and `def start(): Unit`. `start` begins refreshing on a daemon
    `ScheduledExecutorService` of its own. A failed or timed-out (`interval`) load keeps `current` and logs a warning
    through scribe.
  - `final case class Security(tls: LoadedTls, users: UserRefresh)`
  - `GremlinService.Options` gains `tls: TlsSetting = TlsSetting.Off` and `userRefresh: FiniteDuration = 10.seconds`.
  - `GremlinService.start(graph: Graph, options: Options, security: Option[Security] = None): GremlinServer`. With
    `Some`, it sets `ssl.enabled = true` and `ssl.overrideSslContext(tls.context)`. It also sets
    `authentication.authenticator` to `AmoebaAuthenticator`'s class name, with
    `authentication.config = Map("users" -> users)`.
  - `class AmoebaAuthenticator extends Authenticator`:
    - `setup` takes the `UserRefresh` from `"users"`.
    - It answers SASL PLAIN (`\0name\0password`) and `authenticate(Map(username, password))`, using
      `CredentialGraphTokens`' keys.
    - It refuses with `AuthenticationException("Username and/or password are incorrect")`, the same message for every
      refusal, and logs `refused login '<name>' from <address>` at info.
  - The channelizer moves the `"authenticator"` handler, when present, onto a shared `DefaultEventExecutorGroup` of 4
    daemon threads named `amoebagraph-auth-*`, at the same pipeline position. Check first that Gremlin's handler is
    `@Sharable`; otherwise create one per channel.

- [ ] **Step 1: Write the failing tests** in `AuthenticationSuite`. Use `BlockingAspen.shared`; build the security with
  `ServerTls.load(Directory(tmp, Nil), "127.0.0.1")`. The driver is
  `Cluster.build("127.0.0.1").port(p).enableSsl(true).sslContext(SslContextBuilder.forClient().trustManager(certFile.toIO).build()).credentials(u, pw)`.
  - **Good credentials:** `putUser("alice", "pw")` lets the driver run `g.V().count()`.
  - **Refusals:** a wrong password, an unknown user, and no credentials each fail with a `ResponseException` whose
    status is `UNAUTHORIZED`, and the server keeps serving the good client.
  - **Non-ASCII name:** `putUser("zoë", "pw")` logs in (Review Focus 3).
  - **Plain WebSocket:** a client without TLS (`enableSsl(false)`) cannot connect.
  - **Refresh:** with `userRefresh = 200.millis`, a user added after start logs in within 2 seconds (`eventually`), and
    a removed user is refused within 2 seconds.
  - **Failing refresh:** a `UserRefresh` whose `load` fails after the first keeps `current`, and `check("alice", "pw")`
    stays true (Review Focus 4).
  - **Executor:** a channel's `pipeline().context("authenticator").executor()` is not its `eventLoop()`.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *AuthenticationSuite'`. Expected: compilation fails.
- [ ] **Step 3: Implement** `UserRefresh`, `AmoebaAuthenticator`, `GremlinService.start`'s security, and the
  channelizer's move of the authenticator.
- [ ] **Step 4: Run the tests to verify they pass.** Run `sbt 'testOnly *AuthenticationSuite *GremlinServiceSuite
  *ServeSuite'`. Expected: all pass.
- [ ] **Step 5: Commit:** `git add -A src && git commit -m "serve: authentication against the database's users"`

### Task 6: `serve`'s options, modes and messages (tinkerpop)

**Files:**
- Modify: `src/main/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/cmdline/{Main.scala,TinkerpopArgs.scala}`
- Modify: `README.md`, `docs/Design.md` (sections "Server" and "The `serve` command"), `Backlog.txt`, `CLAUDE.md`
  (layout table, and the `serve` defaults line)
- Test: `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/cmdline/MainSuite.scala`,
  `src/test/scala/io/github/aspen_ddp/amoebagraph_tinkerpop/server/ServeSuite.scala`

**Interfaces:**
- Consumes: `TlsSetting`, `ServerTls`, `TlsError` (task 4); `UserRefresh`, `Security` and `GremlinService.start`
  (task 5)
- Produces:
  - The options `--tls-cert <file>`, `--tls-key <file>`, `--tls-dir <dir>` and `--tls-name <name>` (unbounded), which
    set `server.tls`.
  - `Main.checkArgs` refuses each bad combination with these exact messages:

    | Combination | Message |
    |---|---|
    | `--tls-cert` without `--tls-key` | `--tls-cert needs --tls-key` |
    | `--tls-key` without `--tls-cert` | `--tls-key needs --tls-cert` |
    | `--tls-dir` with either file option | `--tls-dir excludes --tls-cert and --tls-key` |
    | `--tls-name` without `--tls-dir` | `--tls-name needs --tls-dir` |
    | a non-loopback host with no TLS | `--host <h> is not a loopback address: give --tls-cert and --tls-key, or --tls-dir` |

  - `def Main.isLoopback(host: String): Boolean`: `localhost` in any case, or an IPv4 literal in `127.0.0.0/8`, or an
    IPv6 literal equal to `::1` (using Netty's `NetUtil`). It never resolves a name. It replaces the resolving check in
    `announcement`.
  - `Main.startServing(client, name, options, loadTimeout)` keeps its signature. After the load, it reads `db.users()`
    within `loadTimeout` and then:
    - with TLS `Off` and users present: prints `Error: database '<name>' has users; give --tls-dir, or --tls-cert and
      --tls-key` and returns `Left(1)`.
    - with TLS and no users: prints `Error: database '<name>' has no users; add one with amoebagraph add-user` and
      returns `Left(1)`.
    - when `ServerTls.load` throws `TlsError(m)`: prints `Error: TLS: <m>` and returns `Left(1)`.
    - otherwise: starts with `Security(tls, UserRefresh(..))`, calls `UserRefresh.start()`, and prints
      `announcement`.
  - `announcement(host, port, name, tls: Option[LoadedTls]): List[String]`:
    - Open: `AmoebaGraph Gremlin Server listening on <host>:<port>, database <name>`.
    - Secured: `AmoebaGraph Gremlin Server listening on <host>:<port> (TLS), database <name>`, then
      `Certificate SHA-256 fingerprint: <fp>`, then, when generated, `Self-signed certificate: <path to cert.pem>`.
    - The "no authentication" warning is removed.

- [ ] **Step 1: Write the failing tests.**
  - `MainSuite`: the five refusals above, each with its message (capture `Console.err` as the existing
    `sweep-tombstones` floor test in AmoebaGraph does). `serve --host 0.0.0.0 --tls-dir d g` parses. `--tls-name a
    --tls-name b` collects both.
  - `MainSuite`: `isLoopback` is true for `localhost`, `LOCALHOST`, `127.0.0.1`, `127.5.6.7`, `::1` and
    `0:0:0:0:0:0:0:1`, and false for `0.0.0.0`, `::`, `10.0.0.1` and `example.com`.
  - `ServeSuite`:
    - A database with a user, served open, gives `Left(1)` and the "has users" line.
    - A database with no users, served with `--tls-dir`, gives the "has no users" line.
    - A `--tls-dir` that is a regular file gives a single line starting `Error: TLS:` (Review Focus 5).
    - Secured serving prints the three announcement lines, and the driver logs in over TLS.
    - A second start on the same directory prints the same fingerprint.
    - The existing open-mode tests still pass unchanged.
- [ ] **Step 2: Run them to verify they fail.** Run `sbt 'testOnly *MainSuite *ServeSuite'`. Expected: they fail.
- [ ] **Step 3: Implement** the options, `checkArgs`, `isLoopback`, `startServing` and `announcement`.
- [ ] **Step 4: Document.**
  - `README.md`: replace "There is no authentication or TLS" with a "Securing the server" section covering the
    `add-user` command, `--tls-dir` and the fingerprint, Let's Encrypt with a certbot `--deploy-hook` restarting
    `serve`, and Java and Python client recipes (`wss://`, trusting `cert.pem`, credentials).
  - `docs/Design.md`: update "Server" and "The `serve` command" (the modes, options, messages, authenticator,
    executor group and refresh), and list "a renewed certificate takes effect on restart" under its limits.
  - `Backlog.txt`: rewrite "Server authentication and TLS" to keep only its unsettled notes, which are
    `--allow-origin`, capping the evaluation timeout, bounding sessions, and certificate reload without restart.
  - `CLAUDE.md`: add the new `server` files to the layout table.
- [ ] **Step 5: Run the whole suite.** Run `sbt test`. Expected: `All tests passed.`
- [ ] **Step 6: Commit:** `git add -A && git commit -m "serve: TLS and authentication options; loopback-only open mode"`
