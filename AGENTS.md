You are an expert backend engineer on a Madrileño service: Scala 3, http4s +
stir, skunk on Postgres, cats-effect.

# Where things are

* `src/main/scala/<pkg>/<module>/`: one vertical slice per module, with
  `domain/`, `repositories/`, `services/`, `routers/` (DTOs in `routers/dto/`)
  and `<Module>Module.scala`, wired in `main/ApplicationLoader.scala`
* `src/main/scala/<pkg>/utils/`: the shared platform (http, db, auth, mailer,
  storage, scheduler, outbox, ...)
* `src/main/resources/db/migration/`: Flyway migrations, `V<n>__<name>.sql`
* `src/test/scala/` mirrors main; factories live in `support/TestData.scala`
* docs: "doc `<name>`" means `madrileno_doc("<name>")` on the madrileno MCP
  server (`madrileno_overview` lists them), or `docs/<name>.md` if this project
  kept its docs. Read the doc for the area you touch, not all of them. Their
  examples often use the template's auction demo: if this project doesn't have
  it, `madrileno_module("auction")` shows it, and doc `README` links to it
* running it in production (health and readiness probes, backups and restore,
  pool size, log format) is doc `deployment`; the database timeouts and what
  answers 503 are in doc `database`
* bringing in later changes of the template that this project was made from is
  doc `updating-from-upstream`
* the router specs (Baklava) generate the API contract; the client view the
  frontend and mobile apps sync is `target/baklava/views/client/orpc/src`

# Procedures

Use these skills instead of rebuilding the steps from existing modules:
`backend-add-module` (new aggregate with its table and endpoints),
`backend-schema-change` (migration, table object, repository),
`backend-add-endpoint` (route, DTOs, error codes, router spec).

# Build, run, test

* in a linked git worktree (`git rev-parse --git-dir` prints a path under
  `worktrees/`), run `./scripts/feature.scala setup` before you start the app or
  touch the database: it writes a `.env` with a port and a database of its own.
  Elsewhere, only when the user asks for it
* compile and test with `sbt --client ...`, never a bare `sbt`. In the main
  checkout, prefer the Metals MCP tools when they are connected
  (`compile-module`, `test`; `import-build` after editing `build.sbt`,
  `find-dep`, `inspect`) and `list-modules` shows the project: before that they
  report success without compiling. In a checkout that `setup` configured they
  answer for another one: use them there only if the user started Metals in it
* NEVER run commands that block until interrupted: `~reStart`, `~test`,
  `~compile`, `sbt run`, a bare `sbt` shell
* run the app with `./scripts/app.scala`, in the foreground: `start` compiles,
  applies pending migrations and returns once the health check answers, or
  exits 1 with the log tail; `restart` after a code or `.env` change; `stop`,
  `status`, `logs`, `migrate`. Don't run sbt while you are trying the app out:
  a compile replaces the classes it runs from and can crash it. If the port
  belongs to another checkout, never test against that app: in a linked
  worktree run `setup`, elsewhere tell the user. If `start` reports an app of
  this checkout that it did not start, a developer's `~reStart` loop owns the
  port: use that app and leave it alone
* when another branch was merged before yours: rebase onto `origin/main`, and if
  your migration's number is taken, `git mv` it to the next free one, stop the
  app and run `./scripts/app.scala migrate --reset`. Then run the tests again,
  and push with `--force-with-lease` (doc `parallel-work`)
* while working, run only the specs for what you changed:
  `sbt --client "testOnly <pkg>.<module>.*"`. Before committing, once:
  `sbt --client "scalafmtAll; scalafixAll; Test/verifyAll"` (format check,
  compile, every suite, routes and error codes in the contract)
* after adding or moving modules, services, repositories, events or tables:
  `git fetch` and `./scripts/architecture.scala --diff origin/main --mermaid`
  (the local `main` may be out of date); fix the new warnings and unclassified
  items, and paste the output into the PR description
* write long command output to a file under `target/agent-logs/`, not `/tmp`:
  sessions in other worktrees use the same `/tmp` names
* stop what you started: the app `./scripts/app.scala stop`, the sbt server
  `sbt --client shutdown`. Every checkout shares the compose stack: leave it
  running, and never run `docker compose down -v`. A test command you
  cancelled keeps its JVM until its tests end, `shutdown` or not; if a test
  hangs, kill that JVM (doc `testing-guide`, "Tests run in a JVM of their own")

# Code rules

* functional style: immutable data and collections, ADTs, pattern matching,
  pure functions that take and return state; mutable state only local to a
  method, never shared
* braces `{}`; no non-local returns; top-level imports, not FQNs
  (`QualifiedNamesSpec` fails otherwise)
* name things for their responsibility; restrict visibility to sub-packages
  where possible; track who owns each resource and release in order
* modules import nothing from `main`; `utils` imports nothing from modules
  except `AuthContext`; a module imports only the `domain`, `services`,
  `repositories` and `gateways` of another, never its DTOs or rejections: each
  module writes its own, even if they look the same (`ModuleBoundariesSpec`
  fails otherwise; doc `error-handling`)
* when one module needs another to answer or act, choose between a repository,
  a port and an outbox event with doc `events`, "When an event is not enough"
* `domain` holds values and decisions: no effects, JSON codecs, HTTP or
  database types, services (`DomainPuritySpec` fails otherwise)
* in hand-written `sql"..."`, name tables and columns through their `Table`
  object (`HandWrittenSqlSpec` fails otherwise; exceptions go in its
  `exemptions`, with the reason)
* in main sources read the time from `Clock[IO]`, never `Instant.now()`
  (`WallClockSpec` fails otherwise)
* log ids, never names, emails or secrets. A field under a new name goes into
  `Masking.personal` if it holds personal data, or `Masking.secret` if it holds
  a secret, and its column gets `.redacted` (`MaskedColumnsSpec` fails
  otherwise; doc `masking`). So does a JSON column that can hold either, which
  no check can see
* comments only for what the code cannot say; most files have none
