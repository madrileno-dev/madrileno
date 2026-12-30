# Scripts

scala-cli scripts under `scripts/` for project lifecycle tasks. Each is self-contained — its `//> using` directives declare deps, scala-cli does the rest. Run them either as executables (`./scripts/X.scala …`) or via scala-cli (`scala-cli run scripts/X.scala -- …`).

Every script follows the same conventions:

- Run it from the project root. `--help` prints what it does and its options.
- It exits `0` on success, and `1` when it ran and found problems or the command it ran failed: broken links, failed `doctor` checks, warnings under `architecture.scala --strict`.
- It exits `2` on bad arguments, or when it can't run here: not the project root, or a missing prerequisite such as the dev console's cached classpath. The error is one line on stderr.

## `init-project.scala`

Use this once, right after cloning the template, to turn it into your project. Renames `madrileno` everywhere, swaps the Scala package, drops the auction showcase domain, removes the template's Apache-2.0 `LICENSE` (generated projects may relicense freely — see the README's License section), pins the upstream sha for the MCP server, and (by default) deletes the local `docs/` tree since the MCP serves them from the pinned ref.

```bash
./scripts/init-project.scala wine-cellar
./scripts/init-project.scala wine-cellar --package winecellar
./scripts/init-project.scala wine-cellar --keep-docs              # keep `docs/` locally
```

If you don't pass `--package`, the package is the project name lowercased with non-alphanumerics stripped (`wine-cellar` → `winecellar`).

What it does, in order:

1. **Sanity checks** — refuses to run if `build.sbt` isn't present, if `src/main/scala/madrileno/` is missing (already renamed), or if `git rev-parse HEAD` can't resolve a sha (init must run from a git clone — the sha gets pinned in `.madrileno-ref`).
2. **Deletes the auction demo** — `src/{main,test}/scala/madrileno/auction/` and any Flyway migration whose filename mentions `auction` or `bid`.
3. **Deletes `LICENSE` and the README's License section** — both describe the template, not your project. The README section explicitly grants projects generated via this script the right to relicense with no attribution required, so add whatever license fits yours.
4. **Rewrites file contents** under every text file outside `.git`, `target`, IDE caches, `node_modules`, and `scripts/`:
   - Drops blocks bracketed by `// scripts:auction-block-start` / `// scripts:auction-block-end` — auction-coupled fragments in test support that can't be deleted as whole files (today: two in `TestData.scala`, one in `TestApplicationLoader.scala`, one in `SchedulerAdminRouterSpec.scala`, one in `OutboxWiringSpec.scala`). The markers must occupy their own line — inline mentions in prose are ignored.
   - Drops `import madrileno.auction.*` lines and `with AuctionModule` lines from the loaders' `extends` chains.
   - Renames `madrileno.<X>` package references to `<package>.<X>`, and the `scala/madrileno` source directory in paths to `scala/<package>`.
   - Renames standalone `madrileno` to `<project-name>` (HOCON `app.name`, `OTEL_SERVICE_NAME`, `PG_DATABASE`, `S3_BUCKET`, README/doc references, etc.). The stack's name in `docker-compose.yml` and the bucket's in `S3_BUCKET` get it in lower case, which Compose and S3 require.
   - **Keeps the template's own names**: links to its GitHub repositories and website, `.madrileno-ref`, `.madrileno-mcp/` and the `madrileno_*` tools.
   - **Skips `docs/mcp.md` and `docs/updating-from-upstream.md`**: they describe the template and its MCP server, so the repo URL and the paths in their examples are upstream ones.
5. **Renames the source directories** — `src/{main,test}/scala/madrileno/` → `src/{main,test}/scala/<package>/`.
6. **Writes `.madrileno-ref`** with the upstream URL (derived from `git remote get-url origin`, falling back to the canonical Madrileño URL) + the sha resolved at step 1. The MCP server reads this to anchor every tool call to a specific upstream commit. Commit it — your collaborators (and Claude) benefit from a shared pin.
7. **Updates `.gitignore`** — makes sure `.madrileno-ref` is whitelisted (the template's `.gitignore` already whitelists it; an older or hand-edited one may not, and its blanket `.*` rule would hide the pin) and adds `.madrileno-mcp/` (the shadow clone the MCP server keeps for serving docs/source).
8. **Deletes `docs/`** unless `--keep-docs`. The MCP server serves docs on demand from the pinned ref; most projects don't need them in-tree.
9. **Rewrites `docs/<X>` link targets** across every `*.md` in the project tree (outside `.git`, `target`, IDE caches, `node_modules`, `scripts/`) to point at upstream at the pinned sha (e.g. README's reference-section links become `https://github.com/madrileno-dev/madrileno/blob/<sha>/docs/<X>`). Matches any link target starting with `docs/` — `.md`, images, anything. Only runs when docs were deleted, so the links stay clickable. Under `--keep-docs` the links stay local.

After running:

```bash
cp .env.sample .env
sbt testFull
```

The init script runs `sbt 'clean; scalafixAll; clean; scalafixAll; scalafmtSbt; scalafmtAll; clean'` itself before printing the next-steps, because the auction surgery leaves a pile of imports that were used only by the now-deleted methods (e.g. `org.http4s.MediaType`, `madrileno.utils.imaging.*`). Two passes because removing one import can free another. The formatter runs after them: removed blocks and a name of another length move alignment and line breaks, and the project's own CI checks the format. Each `clean` makes the next compile a full one, because scalafix can rewrite the wrong imports after a partial one. If that step fails (e.g., `sbt` not on PATH), the script says so and exits `1`; run the command yourself before `sbt testFull`.

If anything's off, `git checkout . && git clean -fd` reverts. It also deletes files of your own that you haven't committed.

### About the marker convention

`// scripts:auction-block-start` … `// scripts:auction-block-end` flags a region that's coupled to the auction demo but can't be deleted as a standalone file (e.g., one method inside a shared `TestData.scala`). The markers are just comments — they have no effect at compile time and live in the source repo permanently. `init-project.scala` deletes whatever's between them (markers included) when it runs.

Adding a new auction-coupled block elsewhere? Bracket it with the same markers and the init script picks it up automatically. Be conservative — every marker is a hard-coded "this is auction-specific, drop on init" declaration that has to stay accurate.

### What it doesn't do

- Doesn't touch your git working tree (no `git add` / `git commit`). Run `git status` after, review, commit yourself.
- Doesn't run `sbt compile`. The compiler is the safety net; running it is your call. (It *does* run scalafix and the formatter through sbt — see above.)
- Doesn't replace the auction examples in the docs it keeps. They still explain the patterns; [docs/README.md](README.md) links to the demo's source.
- Doesn't rewrite prose. Surviving doc files (under `--keep-docs`) get the `madrileno` → `<name>` substitution, but `README.md`, badges, and any project-specific marketing copy are yours to rewrite. Same for `docs/architecture.md`-style "why we did X" notes — they describe the template's reasoning and might or might not match your own.
- Doesn't delete itself. Once you're done renaming, `rm -r scripts/init-project.scala scripts/init` (and this doc, if you want) — the template baggage is yours to keep or trim.

## `scaffold-module.scala`

Generate a new module (aggregate vertical slice) under the project's package — domain, repository, service, router, DTO, module trait, Flyway migration, and three specs (domain, repository, router). Wires the module into `ApplicationLoader`'s `extends` chain and injects a `random<Aggregate>Id()` factory into the shared `TestData` object, both automatically.

```bash
./scripts/scaffold-module.scala Wine wines
```

Two positional arguments:

1. **Aggregate** — PascalCase singular, drives class names: `Wine`, `WineId`, `WineRepository`, `WineModule`, etc.
2. **Plural** — lowercase plural, drives URL segments (`/v1/wines/{id}`) and OpenAPI tags (`tags = Seq("Wines")`).

The script derives the singular lowercase variant from the aggregate (`Wine` → `wine`) and uses it for the module subpackage name, variable names, the SQL table name (`wine`), and the migration filename (`V<N>__wine.sql`). This matches upstream's convention — `V1__user_auth.sql`, `V5__auction.sql`, etc. all use singular table names. The project's root package is auto-detected from the single directory under `src/main/scala/`.

What it does:

1. **Sanity checks** — refuses to run if not in a project root (no `build.sbt` / no `src/main/scala/`), if the project package can't be uniquely identified (must be exactly one directory under `src/main/scala/`), if the templates dir (`scripts/templates/module/`) is missing, if the migration dir (`src/main/resources/db/migration/`) is missing, if `ApplicationLoader.scala` is missing or doesn't contain the expected `HealthCheckModule` anchors, if either target dir (`mainDest`, `testDest`) already exists, if a `<Aggregate>Module.scala` already exists anywhere under `src/main/scala/` (class-name collision with an existing module — e.g. `HealthCheck health_checks` would clash with the built-in `HealthCheckModule`), or if any existing migration already creates a table with the singular's name (e.g. `Auction auctions` when an earlier migration already creates `auction`). All checks run **before** any writes, so a failing precondition leaves the working tree untouched.
2. **Copies the template tree** with placeholder substitution. Files under `scripts/templates/module/main/` go to `src/main/scala/<package>/<aggregate>/`; `test/` goes to `src/test/scala/<package>/<aggregate>/`; `migration/` files become `V<next>__<name>.sql` under `src/main/resources/db/migration/`, where `<next>` is the highest existing `V<N>` plus one.
3. **Auto-wires** by inserting both `import <package>.<aggregate>.<Aggregate>Module` and `    with <Aggregate>Module` into `ApplicationLoader.scala`, anchored on the `HealthCheckModule` import and `with` clauses (always present in the framework's stock loader). Imports are not sorted alphabetically at insertion — `sbt scalafixAll` (recommended in the next-steps printout) reorders them.
4. **Injects the test-data id factory** into `src/test/scala/<package>/support/TestData.scala` — both `import <package>.<aggregate>.domain.<Aggregate>Id` and a `random<Aggregate>Id(): <Aggregate>Id = <Aggregate>Id(randomUuid())` line, anchored on the `UuidV7` import and the `// scripts:scaffold-id-factories` marker. The import is targeted at `<Aggregate>Id` rather than a domain wildcard, so scaffolding a second module can't introduce an ambiguous name into `TestData`. The generated specs call `TestData.random<Aggregate>Id()` instead of minting raw UUIDs, so the output passes the `noRandomUuid` scalafix lint (which bans `UUID.randomUUID` in tests too) out of the box. Like the loader import, the injected import is sorted by `scalafixAll` afterwards. Both anchors are checked in the preflight phase, so a project missing them aborts before any files are written.

After running:

```bash
sbt 'compile; scalafmtAll; scalafixAll'
```

`compile` verifies, `scalafmtAll` formats the generated files, `scalafixAll` reorders the auto-wired import in `ApplicationLoader.scala` (which the script inserts in a fixed position rather than guessing alphabetic order). The generated module compiles green out of the box.

What the scaffold ships:

- **Domain** — `id: <Aggregate>Id`, `name: <Aggregate>Name` (an opaque type over `String` with a non-empty validation), and audit fields `createdAt: Instant`, `updatedAt: Instant`, `deletedAt: Option[Instant]` on the case class itself (the auction module's convention). A `<Aggregate>.create(id, name, now)` smart constructor on the companion sets audit fields. A `rename(newName, now): Either[RenameRejection, <Aggregate>]` behavior method bumps `updatedAt` — the worked example for the behavior-on-values pattern; replace it with your aggregate's real transitions.
- **Repository** — `save`, `find`, `softDelete`, and the auction-style `update[E](id, f: <Aggregate> => Either[E, <Aggregate>]): DBInTransaction[Option[Either[E, <Aggregate>]]]` that does `SELECT … FOR UPDATE` and persists atomically on `Right`. The `name` field is a starter — feel free to delete or rename. Add more domain fields by editing the case class, the `Row`, the `Table` mapping, the DTO, and the migration in lockstep.

### Placeholder substitution

The templates use these placeholders (substituted both in filenames and contents):

- `__Aggregate__` → the PascalCase argument (`Wine`)
- `__Aggregates__` → capitalized plural, derived from the plural argument (`Wines`) — used for OpenAPI tags
- `__aggregates__` → the plural argument (`wines`)
- `__aggregate__` → the lowercase singular, derived (`wine`)
- `__package__` → the auto-detected project package (`madrileno` in the template, your own name after `init-project.scala`)

Substitution order is preserved (longer plural forms before shorter singular forms), but with the current placeholders the order is cosmetic — the trailing `__` on each token means `__aggregate__` is not a substring of `__aggregates__`, so neither shadows the other regardless of pass order. The convention is there as a habit if you add overlapping placeholders later.

### What it doesn't do

- Doesn't generate a service spec. The service is a thin wrapper around the repository in the scaffold; add a spec when there's real service logic.
- Doesn't enforce ownership / authorization. The generated router takes the `AuthContext` (so the route is gated by the framework's auth gate) but doesn't yet scope queries by `authContext.userId` — that's where you fill in the domain rules.
- Doesn't run `sbt compile`, `scalafmtAll`, or `scalafixAll`. All three are bundled into one command in the next-steps printout; `scalafixAll` is the one that sorts the auto-wired import in `ApplicationLoader.scala`.

## `dev-console.scala`

Boots a Scala 3 REPL with the project's wire graph live — the `ApplicationLoader` is constructed against the real dev Postgres / sttp HTTP client / scheduler / S3 / event bus, and bound to `app` at the prompt. `run(io)` executes an `IO[A]` synchronously, `db(action)` does the same inside a Skunk session.

```bash
./scripts/dev-console.scala
```

The first `app` reference at the prompt boots the application (scala-cli REPL initialises top-level vals lazily). The banner fires then. Subsequent references are free. Example:

```
scala> db(app.userRepository.find(UserId(UUID.fromString("..."))))
madrileno dev console — env=Dev
  app        the ApplicationLoader (transactor, repositories, services)
  run(io)    execute an IO[A] and return A
  db(action) execute a DB[A] inside a session
val res0: Option[User] = Some(User(...))
```

### How it works

The wrapper depends on a cached classpath at `target/console-classpath`, written by a hook on the `Compile / compile` task in `build.sbt`. Compile is the right trigger because the cached classpath includes `target/scala-3.8.2/classes` — the project's own compiled output — so the file is only useful after a successful compile.

- Fresh clone: run `sbt compile` once. Resolves deps, compiles project, writes the cache.
- Source change: next `sbt compile` (including via `~reStart` / `~test`) refreshes the cache.
- Deps change in `build.sbt`: same — next `sbt compile` resolves new deps and rewrites the cache.
- Daily dev: nothing extra needed; the file stays valid as long as compile is current.

If the cache is missing, the wrapper prints `run \`sbt compile\` first` and exits 2. In a linked git worktree without a `.env` it exits 2 as well, because the app's defaults would open the main checkout's database.

Boot time: `./scripts/dev-console.scala` returns a REPL prompt in ~5s (scala-cli compile + JVM warmup). The actual `ConsoleApplication.boot()` (DB pool, HTTP client, scheduler, S3 backend, event bus) only runs on first `app` reference and adds ~3-5s to that first call.

### What it doesn't do

- Doesn't enforce a read-only mode. `db(...)` writes are live against the dev DB. There's no audit log of REPL commands. A prod-safe console (read-only by default, `--prod` flag, audit trail) is a separate effort.
- Doesn't auto-refresh the classpath. If you bump a dep and don't recompile, the cached classpath is stale; the wrapper happily uses it and you'll get a `ClassNotFoundException` at boot for the new dep. Run `sbt compile` to refresh.
- Doesn't emit OTel traces. `ConsoleApplication` wires noop `Tracer` / `Meter`, so REPL commands don't clutter the dev OTel pipeline.
- Doesn't emit app logs. scala-cli's REPL launcher bundles `slf4j-api 1.7.x`, which loads ahead of the project's `2.0.x` and finds no matching binder (logback 1.5 ships the 2.x SPI). The `SLF4J: Defaulting to no-operation` warning at startup is the visible side; the practical effect is that logback-routed logs from your code are silently dropped in the REPL. For "what did this service do?" debugging, wrap calls in `run(...)` and inspect the return value directly.

## `doctor.scala`

Smoke-tests the dev setup. Run it after a fresh clone, or whenever something feels off ("which thing is broken?"). Diagnose only — does not start anything for you. Exit code 0 on all-green, 1 if any check fails (so CI can use it as a gate later).

```bash
./scripts/doctor.scala
```

Output on a healthy box:

```
✓ .env present
✓ docker available (Docker version 25.0.2, build 29cf629)
✓ docker compose services up
    postgres       Up About a minute (healthy)
    mailpit        NOT RUNNING (full profile, optional)
    silo           NOT RUNNING (full profile, optional)
    openobserve    NOT RUNNING (full profile, optional)
✓ own port and database (port 9000, madrileno)
- compose settings match the main checkout (skipped: not a linked worktree)
✓ postgres reachable (localhost:55432)
✓ database owner (madrileno has no owner on record)
- mailpit reachable (skipped: mailpit not started; part of the full profile: docker compose --profile full up -d)
- silo reachable (skipped: silo not started; part of the full profile: docker compose --profile full up -d)
- openobserve reachable (skipped: openobserve not started; part of the full profile: docker compose --profile full up -d)
✓ app responding (http://localhost:9000/v1/health-check → 200)
- workspace root up to date (skipped: the parent directory is not a generated workspace)

All 7 checks passed (5 skipped). Happy hacking.
```

With `docker compose --profile full up -d` the skipped lines of the three services become real HTTP checks.

On failure, each failed check prints a one-line `Hint:` pointing at the command that fixes it (`cp .env.sample .env`, `docker compose up -d`, `./scripts/app.scala start`, etc.). Failures don't cascade — every independent check runs so you see the full picture in one shot, not iteratively. In a git worktree without a `.env`, the checks that need its settings are skipped, since they would look at the main checkout's port and database: own port, compose settings, Postgres, database owner and app.

The checks:

| # | Step | Notes |
| - | ---- | ----- |
| 1 | `.env` present | Hints `cp .env.sample .env`, or `./scripts/feature.scala setup` in a git worktree. |
| 2 | `docker` CLI available | Skips compose-services check on failure. |
| 3 | docker-compose services running | Fails only when postgres is down. Lists mailpit / silo / openobserve too, marked optional: they belong to the `full` profile. |
| 4 | Own port and database | Fails when another worktree's `.env` has the same `PORT` or database, and says in which checkout to run `./scripts/feature.scala setup`. |
| 5 | Compose settings match the main checkout | In a git worktree only. Names the settings that differ, not their values: every checkout runs the same compose stack, so a different value recreates its containers. |
| 6 | Postgres TCP socket open on `PG_PORT` | Reads `.env` for the port (falls back to `.env.sample` if `.env` is missing). |
| 7 | Database owner | Connects and reads [who owns the database](#who-owns-a-database). Fails when it is another checkout, or when Postgres refuses the user. Skipped when Postgres is down or `PG_HOST` is another machine. |
| 8–10 | Mailpit / Silo / OpenObserve HTTP health endpoints | `GET /api/v1/info`, `/minio/health/live`, `/healthz` respectively. Skipped, not failed, when the service isn't started: the Postgres-only stack is complete. |
| 11 | App responding | `GET http://localhost:$PORT/v1/health-check`. Fails when the port belongs to an app in another directory, and names it. Hints `./scripts/app.scala start` on failure, and outside a git worktree also `~reStart` in an sbt shell to rebuild on save. |
| 12 | Workspace root up to date | Runs `workspace.scala check` on the parent directory when it holds a generated `AGENTS.md`; skipped otherwise. Hints `./scripts/workspace.scala generate`. See [workspace.md](workspace.md). |

### What it doesn't do

- Doesn't look inside the database: whether migrations are pending is something `./scripts/app.scala migrate` and the app's log tell you.
- Doesn't auto-fix. "Doctor" is a smoke test, not a setup script. Copy-paste the hint; running the actual command is your call.
- Doesn't check OS-level prereqs (sbt installed, JDK version, etc.). Those would have failed earlier (you couldn't have run this script). If you want a full bootstrap check, that's a different scope.
- Doesn't follow `S3_ENDPOINT` / `OTEL_EXPORTER_OTLP_*_ENDPOINT` from `.env`. The Silo / OpenObserve port checks use the host ports from `docker-compose.yml` (59000 / 55080). Doctor's scope is "is the local dev stack up", not "is whatever the app is configured to talk to up". If you've pointed the app at remote Silo / OpenObserve, the local doctor checks are still meaningful for the dev stack itself; if you've also customised the compose port mappings, doctor needs a matching tweak.

## `mcp-server.scala`

Serves the upstream Madrileño reference, at the commit pinned in `.madrileno-ref`, to an AI coding assistant over the Model Context Protocol on `localhost:8910`. See [mcp.md](mcp.md) for the tools it offers and how to wire it into Claude.

## `architecture.scala`

Draws a map of the project's architecture from its source:
- modules, which are the traits named `*Module` outside `main/` (a sealed one is a type, not a module), with what each one consumes and provides and the routes, tasks, outbox subscriptions, mail previews and lifecycles it contributes
- the classes each module wires, such as its services, repositories, routers and gateways
- references between modules, from imports, exports and fully qualified names
- event-bus topics and outbox events, with their publishers and subscribers. A payload type matches whether it's written qualified, like `Events.Order`, or by its name alone.
- tables, with the module that owns each one, the modules that use it and, in the JSON and a diff, its columns. A `Table` object can also extend a class that extends `Table`.
- migrations in version order, with the tables each one creates, alters, drops, indexes or writes to, leaving out the temporary tables it creates
- scheduled tasks: one-time, recurring with their cron or interval, and custom, with the code that schedules them
- warnings where the code drifts from the template's conventions

It reads source only: no compile, no running app, no database. It works on a branch that doesn't compile and on any checkout you point it at.

```bash
./scripts/architecture.scala                          # the working tree → target/architecture/architecture.html
./scripts/architecture.scala --diff origin/main       # what changed since main → target/architecture/architecture-diff.html
./scripts/architecture.scala --diff origin/main --mermaid   # the same diff as Mermaid, for a PR description
./scripts/architecture.scala --mermaid                # the whole map as Mermaid
./scripts/architecture.scala --project ../other-app   # another checkout
./scripts/architecture.scala --out /tmp/map.html      # write the HTML elsewhere
./scripts/architecture.scala --json                   # print the model as JSON
```

`--out` names the HTML file, so it can't be combined with `--mermaid` or `--json`, which print to the terminal.

In the JSON, module ids, a module's `files` and `changedFiles`, a component's `file`, `changedOutside` and the `definedIn` of topics and events are paths below the project's package directory, and migrations are paths below `src/main/resources/db/migration`. Every `loc.path` is a path from the project directory.

`--diff <ref>` compares the merge-base of `<ref>` and `HEAD` (what a GitHub pull request compares against) with the working tree, uncommitted and untracked files included. Run `git fetch` first and use `origin/main`: all worktrees of a clone share its local `main`, which is as old as the last pull, and after a rebase the diff would count features merged since then as yours. The base revision is read from a temporary copy; the working tree, index and branches are left alone. Modules and files are matched by their path below the project's package, so a diff across `init-project`'s rename still lines up. Tables are matched by their SQL name, topics and events by their name, tasks by their module and name, and migrations by their file. It needs the history back to the merge-base, so in CI check out with full history, such as `fetch-depth: 0` for `actions/checkout`.

The HTML is one file. It has:
- the metrics
- a module diagram at three levels of detail: modules only, with the classes they wire, or with tables and events too. Zoom buttons scale it, and it starts fitted to the page. At the first two levels, an event between modules is a dotted arrow from the module that publishes it to each module that subscribes, labelled with the event; with tables and events, the event is a box of its own instead. A port is a dotted arrow at every level, from the module that asks to each module that answers. An event published and consumed inside one module gets no arrow. Modules under `utils/`, the platform the template ships, stay off the diagram and the module list unless a diff changes them or a dependency on them, together with the tables and events only they touch; the header counts the hidden ones, and the events, tables and warnings sections still list them.
- a list of the modules. Clicking a module there or in the diagram shows its details and focuses the diagram on it. The focused diagram has the module and the modules it depends on or that depend on it. With tables and events shown, it also has the modules on the other side of its tables and events. Clicking the focused module again, or **Show all modules**, goes back to the diagram shown before.
- the events, tasks and tables views. A task's name is the string it's given, also through a `val` holding a string, either `TaskName` declared in the same file or `Names.TaskName` declared in `object Names`; a name the code computes, like the outbox's per-consumer delivery tasks, is shown as the expression that computes it. A helper that builds a task from a name it's given as a parameter isn't a task. "Scheduled from" lists the classes that call `instance(…)` on the task, matched by the name of the `val` or `def` that holds it. When two modules hold a task in a `val` or `def` of the same name, a call goes to the one in its own module, and to neither when that doesn't settle it. Recurring tasks have none, since the scheduler registers them at startup.
- the migrations
- in a diff, the files whose code changed in `main/` and in platform packages without a module, which no module box shows
- the warnings

The diagram is drawn by Mermaid, which the page loads from jsDelivr: a pinned version, checked against an integrity hash. Without network access the page says so in place of the diagram, and the rest of it still works.

In a diff, added, removed and changed items are marked. A module whose code changed while its architecture didn't, say a method body rather than a dependency, gets a dotted outline and lists the changed files in its details. So does a wired class whose file changed while its dependencies didn't, also inside a module that changed for another reason. An outbox event or bus topic whose payload type's file changed while its publishers and subscribers didn't gets it too, since its consumers depend on that payload; it is marked in the events table and listed under the Mermaid diagram. So is a table whose columns changed, meaning a `column` added, removed or given another codec, or that an added, changed or removed migration creates, alters, drops, indexes or writes to, with `insert`, `update`, `delete`, `truncate`, `merge` or `copy … from`, though not in the dollar-quoted body of a function or procedure it creates, which creating doesn't run. Comments and formatting don't count in Scala. In a migration any edit but to its line breaks counts, since Flyway's checksum covers everything else, and a database that applied the old version then fails Flyway's validation. Such a module joins the changes diagram without pulling in its neighbours, while such a table, topic or event brings in the modules on its arrows. **Changed only** hides the rest and draws just the changes and their direct neighbours at the chosen level of detail. With tables and events, it has the boxes of the Mermaid output, plus any changed classes that the Mermaid output leaves out past 30 boxes.

Without `--diff`, the Mermaid output is the whole map with the current metrics, warnings and unclassified items. It draws the classes each module wires inside it while that stays within 30 boxes. With `--diff`, it starts with the [blast radius](#blast-radius) and shows only the changed modules, tables and events, plus their direct neighbours. Added, removed and changed wired classes are drawn inside their modules; past 30 boxes they're left out. Past 80 boxes, 300 arrows or 50,000 characters of diagram text, which is more than GitHub renders, the output is a list of what was added, removed and changed instead of a diagram. What changed in a changed module is listed under the diagram, since its box alone doesn't say: its members, its references, the classes it wires and their constructor parameters, the tables, topics, events and tasks it now owns or no longer owns, and whether `ApplicationLoader` mixes it in. Writing a type qualified or by its name alone isn't a change. Tables, topics and events that only code outside the modules owns and uses aren't drawn; when they're added, removed or changed, they're listed under the diagram instead. A task added, removed or changed, inside a module or not, counts as an architecture change too. Modules whose code changed without an architecture change are listed under the diagram with their files, together with the changed files in `main/` and in the platform packages, and the tables whose columns or migrations changed. Then come the added, removed and changed migrations, the added, removed and changed tasks, such as a new cron job, with a changed task's old kind or schedule and its new or dropped callers, the new warnings and the new unclassified items. When code is all that changed, the output says there are no architecture changes and still lists all of this. Past 60,000 characters in all, near what GitHub accepts in a description, the output shrinks in steps until it fits: the new warnings and unclassified items are cut to their first 100 each, then the lists of changes give way to a pointer to the HTML, then the warnings and unclassified items are cut to 10 each, and last the diagram gives way to the list of what was added, removed and changed, with up to 100 warnings and unclassified items each, then 10.

A solid arrow between modules is a dependency of the code, labelled with its kind:
- **`wires`** lists the cake members one module takes from the other, such as `wires userRepository`. A member whose type is a trait of the module that asks for it isn't one: the module that defines it answers a port.
- **`imports`** lists the other module's packages it imports types from: `domain`, or `module` for its root package. An event type names its package too, such as `imports services`, and so does a wired type on an arrow that doesn't wire it, which happens in a diff when only the import is new.
- **`uses`** names types from the other module's `services`, `repositories`, `routers` or `gateways` that wiring doesn't explain, such as `uses PriceCalculator` for a helper object taken from another module's `services`. In a diff, a type newly used next to ones the arrow already uses gets an arrow of its own, like a newly wired member.

A dotted arrow shows what happens while the application runs, so it points from the module that starts it. It isn't a dependency of that module's code, and the metrics don't count it:
- **`event`** names an event that the first module publishes and the second reacts to.
- **`asks`** names the [ports](module-anatomy.md#ports-when-the-dependency-would-point-the-wrong-way) of the first module that the second one answers, such as `asks AccountObligations`. The import goes the other way, with the solid arrow. In review, a new `asks` is worth the question whether it needs an answer, or [should be an event](events.md#when-an-event-is-not-enough).

Several things count as explained:
- a wired member's type, its supertypes, and the types in their public method signatures and public fields, meaning `val`s and `var`s in the body or the constructor and a case class's fields, such as a result type a wired service returns
- a wildcard import of their package
- event types, wherever they live, since events are how modules are meant to talk
- a port the module answers by implementing it, and the types in its public method signatures. A trait counts as a port when the other module's trait asks for it: as an abstract member, through a `*Provider` trait that the other module declares and extends itself, or as a part of a type it asks for, such as `AccountChecks` whose constructor or companion takes `AccountCheck`s. A module that uses another's port without implementing it, or imports it with a wildcard, is still a `uses`

So `uses` marks a module reaching into another module's internals around the cake, which is worth a look in review. The arrow is thick when those internals include repositories. The template has none. In the details panel, each reference says whether wiring, an event, a port or a port's signature explains it.

### Metrics

Six numbers summarise the architecture. For each one, lower is better. They move for different reasons:
- **Propagation cost, largest cycle and stable-dependency violations** move only when the module structure or wiring changes.
- **Size concentration** moves a little as code grows.
- **Cake bypasses** move when an import reaches into another module's internals.
- **Drift** moves with every new warning or unclassified item.

The metrics:
- **Propagation cost:** the share of other modules a change in one module can reach through dependencies. This is MacCormack, Rusnak and Baldwin's measure, without counting a module as reaching itself, so 0% means no ripple at all. Merging modules lowers it, because fewer modules leave fewer pairs to ripple between, so read it together with size concentration.
- **Size concentration:** how much of the feature code sits in one module. It's the Herfindahl index of each feature module's share of the lines of code, counting only lines that hold code (comments and blank lines don't), with `utils/` left out: 100% when all the code is in one module, lower as it spreads out. Merging modules always raises it, so collapsing a project into a god module can't pass as an improvement.
- **Largest cycle:** the number of modules in the biggest group that all depend on each other, or 0 when there are no cycles.
- **Stable-dependency violations:** dependencies on a module that changes more easily than the one depending on it (Robert Martin's Stable Dependencies Principle). A module's instability is its outgoing dependencies divided by all its dependencies, in and out.
- **Cake bypasses:** the number of `uses`, meaning types taken from another module's internals around the wiring.
- **Drift:** warnings plus unclassified items.

With `--diff`, the Mermaid output adds a table under the diagram with the base and branch values, each marked better, worse or the same. When nothing moved, it's a single line. The HTML page shows the same numbers in a metrics section, and the details panel gives each module's dependents, dependencies and instability.

The metrics are also in the `--json` output, under `metrics`. To follow them over time, run the script at the commits you care about, for example in a temporary worktree:

```bash
git worktree add /tmp/arch-at abc1234
./scripts/architecture.scala --project /tmp/arch-at --json | jq '.metrics.head'
git worktree remove /tmp/arch-at
```

### Blast radius

With `--diff`, the line under the heading of the Mermaid output, and the first card in the HTML page's metrics, says how far the change reaches and whether it's hard to undo, so a reviewer can decide how closely to read it:
- **High:** the changed modules and the modules that depend on what changed make up at least half of the modules that existed before the change, or something is hard to undo.
- **Medium:** another module depends on what changed, or two or more modules changed.
- **Low:** at most one module changed, and no other module depends on what changed.

What changed means the removed modules, the modules whose code changed or that `ApplicationLoader` started or stopped mixing in, the changed tables, topics and events, and the changed code outside the modules. A module whose code didn't change hasn't changed, even when its arrows do, say because platform code started importing a type it uses. A module depends on a changed module when it imports from it, even a type that platform code imports too and the map draws no arrow for, or takes wiring from it. Only direct dependents count: in an app whose modules form a cycle, following dependents of dependents would reach nearly every module from any change. A module depends on a table when it uses it, and on a topic or event when it publishes or subscribes to it. A table changes when its columns or its owner change or a migration touches it, and a topic or event when its owner or its type changes, meaning the type's definition, its companion object or the subtypes declared next to it; a module that starts or stops using one doesn't change it for the others. A module depends on changed code outside the modules when it imports a definition there that changed, or one that extends a changed definition there, such as a base trait mixing in shared directives: a class, trait, object, enum, type, method, value or given declared at the top level of a file. Moving a definition to another file of its package doesn't change it. With a wildcard import, that's the definitions the importing file names, and with a `given` import, the givens. Added modules are named but not counted, since no code depended on them before. Changed code that no module imports, such as the wiring in `main/`, is mentioned but not counted.

Hard to undo:
- an added migration, or a statement added to a repeatable (`R__`) one, that drops or renames a table, drops, renames or changes the type of a column, or updates, deletes, truncates or merges rows, in a table it doesn't create itself
- an edited versioned migration, or a removed one, since a database may already have run it. A repeatable migration is meant to be edited: it runs again when it changes.
- a changed payload type of an outbox event, meaning the type's definition, its companion object or the subtypes declared next to it, since the events already stored keep the old shape

Adding tables, columns and indexes, and inserting rows, isn't, and neither is a statement in the dollar-quoted body of a function or procedure the migration creates, unlike one in a `do` block. The level measures how far a change reaches, not whether it's right: a one-line change to a calculation in a module nothing depends on is low. In the JSON, it's under `blastRadius`, with the changed, added and reached modules, the reasons, and the changed files whose changes no module imports.

### Warnings

- **Not mixed in:** a `*Module` trait that `ApplicationLoader` doesn't extend, either directly or through a trait that extends it, such as a trait outside the modules that groups them or another `*Module` trait.
- **Unprovided member:** a module consumes a member that nothing provides, neither another module, nor `main/`, nor the platform packages.
- **Module cycle:** modules that depend on each other through imports or wired members. Importing another module's event type to subscribe to it counts too, since it's a compile-time dependency, even though the arrow isn't labelled `uses`. A type that platform code under `utils/` itself imports from a module, such as `AuthContext`, counts as platform and creates no dependency. In a diff, a cycle is new only when its modules weren't all in one cycle before, so breaking part of a cycle doesn't raise a new warning.
- **Subscriber without publisher:** something subscribes to a topic or outbox event that nothing publishes. Publishing an event nobody subscribes to yet is fine.
- **Cross-module table use:** a module references another module's or the platform's `Table` object. Packages under `utils/` may use each other's tables, since the platform is built as one; a feature module using a `utils/` table still warns.
- **Duplicate table:** `Table` objects in different modules declare the same table. The map shows the table once, owned by the module of the first declaration, with the users of every declaration.
- **Duplicate topic:** two `topic` calls use the same name, so their buses share one channel. The map shows the topic once, as the first declaration, with the publishers and subscribers of every declaration.
- **Duplicate event:** two `DomainEventDescriptor`s use the same event type, so the outbox can hand one type's payload to the other type's subscribers. The map shows the event once, as the first declaration, with the publishers and subscribers of every declaration.
- **Duplicate task:** two tasks use the same name, which the scheduler needs to be unique. The map lists each of them under its own module. Names the map shows as the expression that computes them aren't compared.
- **Migration table without `Table`:** a migration creates a table that no `Table` object declares, and no later migration drops or renames it. Migrations are read in version order.

### Unclassified

The map reads source, not compiled code, so some things can't be resolved:
- a `publishTransactionally(event)` whose argument doesn't show its type
- an outbox event published or subscribed to without a `DomainEventDescriptor`, or whose type name descriptors in several modules share. Of several, the map picks the one declared by the module the file imports the type from, or, without such an import, by the file's own module.
- an `EventBus[T]` used where no topic has the type `T`, or where several topics do and the bus could be any of them. Of several, the map picks the one topic declared by the module the file imports `T` from, by name or with a wildcard, or, without such an import, by the file's own module.
- a `wire[X]` whose class isn't in the module, naming the module the class is in when the map finds it, and a `new X(…)` of another module's class
- a topic or `Table` whose name isn't a string literal, including a name a `Table` subclass passes on in a way the map can't follow
- an `OutboxSubscription` whose consumer, or a `DomainEventDescriptor` whose event type, isn't a string literal
- a `given DomainEventDescriptor[…]` that isn't built by a `DomainEventDescriptor(…)` call
- a task built from a descriptor that isn't a `TaskDescriptor(…)` call, such as one held in a `val`
- a second `*Module` trait in a package that already has one, when they aren't both mixed into `ApplicationLoader`; only the mixed-in trait is mapped, or the first by name when neither is. When both are mixed in, they're mapped as one module.
- a file whose package is outside the project's root package
- a file that doesn't parse

Instead of guessing, the map lists these under **Unclassified**, each with its location.

`--strict` exits 1 when there are warnings or unclassified items. With `--diff`, only new ones count. A directory without `src/main/scala` or without a `*Module` trait is an error, so `--strict` can't pass on the wrong directory. The template's CI runs it on the template and on a freshly initialised project.

### What it doesn't do

- **Doesn't read the SQL in Scala code.** A repository's queries don't count as using a table; only references to its `Table` object do.
- **Doesn't analyse tests.**
- **Doesn't nest SQL block comments.** Postgres does, but the map ends a migration's block comment at its first `*/`, so in `/* a /* b */ create table c (…) */` the `create table` counts.
- **Reads only the project's package directory.** A file elsewhere under `src/main/scala` isn't read.
- **Doesn't parse syntax newer than scalameta's.** A file using experimental syntax scalameta doesn't support yet, such as `tracked` parameters, is listed as unparseable, and a module whose trait is in that file is left out of the map, so the modules that consume its members warn.
- **Doesn't resolve types.** A wildcard import counts as a reference to the package, not to each symbol in it. A bus reached through another object, such as `deps.bus.publish(…)`, or inherited from a parent class is matched by its name, so it's found only when the buses that classes declare with that name all have one type, written qualified or not. A bus passed as a parameter or matched by a typed pattern is known by its type, and one typed by a type parameter, like `EventBus[E]` in a generic helper, isn't a use. Neither is a bus held in an untyped local `val`, like `val bus = deps.bus`.

## `app.scala`

Starts, stops and inspects the app as a process of its own, outside the sbt server. It is the path for scripts and coding assistants; a developer with an sbt shell open can keep using `~reStart`.

```bash
./scripts/app.scala start                # compile, run in the background, wait for /v1/health-check
./scripts/app.scala migrate              # apply pending Flyway migrations without starting
./scripts/app.scala migrate --reset      # drop everything in this checkout's dev database first, then migrate
./scripts/app.scala claim                # record that the database in .env belongs to this checkout
./scripts/app.scala restart              # after a code or .env change
./scripts/app.scala status               # exit 0 when the app it started answers
./scripts/app.scala logs --lines 100     # the end of the newest file in logs/
./scripts/app.scala stop                 # SIGTERM, then SIGKILL after --grace seconds (default 50)
```

### How it works

- `start` runs `sbt --client compile` (skip it with `--no-compile`) and `migrate` (skip it with `--no-migrate`), reads the runtime classpath that `compile` caches in `target/console-classpath`, finds `<package>.main.Main` among the compiled classes, and launches it on the script's own JDK with the JVM options `build.sbt` sets in `javaOptions` (copied in `scripts/app/Launch.scala`, so change both) and the variables from `.env` layered over the environment, the way `reStart` does. The process's console output goes to `target/app/app.out.log`; the application log is wherever logback writes it, `logs/` by default.
- It then polls the health check once a second for `--timeout` seconds (default 60). Ready: exit 0 with the URL and pid. Died first: exit 1 with the last log lines. Still not answering at the deadline: the process is stopped and exit 1, so a failed `start` never leaves a half-started app behind.
- The pid is kept in `target/app/app.pid`. `status`, `stop` and `restart` work from it; a stale file left by a process that is gone is removed and reported.
- When something it did not start is on the port, `start` and `stop` exit 1 and leave it alone. `lsof` tells them which directory it runs in: an app of this checkout, usually a `~reStart` loop, is one to use; one of another checkout is named, with the checkout that has to run `feature.scala setup`. Without an answer from `lsof` they say that it is not clear whose app it is.
- The health probe is a plain HTTP/1.0 request on a socket it closes at once. A pooled keep-alive connection would make the app's graceful shutdown wait out `HTTP_SHUTDOWN_TIMEOUT`, and `stop` would take 30 seconds instead of 3.
- `migrate` runs `<package>.main.MigrateMain` in the foreground with the same classpath and environment.
- Before they compile, `start` and `migrate` look at the database in `.env` and create it when it is missing. They need to reach Postgres for that, and say so when they can't.

### Who owns a database

Every checkout has a database of its own on the shared Postgres. The launcher records the owner as a comment on the database, `dev checkout: <directory>`, so that no checkout migrates, resets or drops another one's data:

| The database in `.env` | `start`, `migrate` | `migrate --reset` |
| --- | --- | --- |
| does not exist | create it, owned by this checkout | the same |
| belongs to this checkout | work | works |
| belongs to another checkout that is still there | refuse and name it | refuses |
| has no owner on record, or one that is gone | work | refuses until you run `claim` |

Only creating a database and `claim` write the owner down. The database of the main checkout comes from docker compose, so it has none until you run `claim` there once. When another existing checkout owns the database, `claim` needs `--take-over`, and names that checkout.

`migrate --reset` is for a migration that you edited or renamed before it was merged. It also refuses while an app is on the port, and unless `APP_ENVIRONMENT` is `dev`.

All of this applies only when `PG_HOST` is this machine. With any other host, `start` and `migrate` neither create the database nor look for an owner, and `--reset` and `claim` refuse. A role without the right to create databases gets the `CREATE DATABASE` statement to pass on to an administrator.

Exit codes: 0 ok, 1 the app is not in the asked-for state or failed to get there, 2 bad arguments, not the project root, no `.env` for a command that needs one, or a linked worktree whose `.env` has the main checkout's port or database. The main checkout only prints a warning when a worktree shares them, so a stray worktree cannot stop it.

### What it doesn't do

- It doesn't watch sources. Rerun `restart` after a change, or use `~reStart` in an sbt shell.
- It doesn't protect the running app from sbt. The app runs from the class files in `target/`, and a compile replaces them. If the app needs a class at that moment, it dies with a `NoClassDefFoundError`: `start` it again, and don't compile or test while you are trying it out.
- It doesn't start the compose stack. `doctor.scala` tells you what is missing.
- It doesn't guard `~reStart` or `runMain MigrateMain`: those use whatever `.env` names. Run every checkout but the main one through the launcher.
- It doesn't manage the sbt server. `sbt --client shutdown` still stops that one, and no longer takes the app down with it.

## `feature.scala`

Lets several checkouts of the project run next to each other: git worktrees, or a second clone. Each gets its own port and its own database on the shared Postgres. What else they share, and what to do about migrations, is in [parallel-work.md](parallel-work.md).

```bash
git worktree add -b feat/invoices ../shop-invoices
cd ../shop-invoices
./scripts/feature.scala setup            # a .env with a port and a database of its own
./scripts/app.scala start                # creates the database, migrates, starts

./scripts/feature.scala setup --name pay # name the database yourself; required the first time in a second clone
./scripts/feature.scala prune            # list databases whose checkout is gone
./scripts/feature.scala prune shop_pay   # drop the ones you name
```

### How `setup` works

- It starts from this checkout's `.env`. Without one it copies the main checkout's, so your keys come along, and without that `.env.sample`. The copy keeps the file's permissions. A `.env` that is a link becomes a file of its own.
- It changes `PORT`, `BASE_URL` and `PG_DATABASE`, and leaves every other line as it is. `BASE_URL` keeps its host; one without a port stays, with a note.
- The port is the first of ten in a row between 20000 and 29999 that no other checkout uses and nothing listens on. Where the search starts depends on the directory, so a checkout usually gets the same port again.
- The database is named after the main checkout's and the branch, `shop_feat_invoices`, or after `--name`. When another checkout has that name already, a hash of the directory is added.
- Running it again changes nothing, unless something else has taken the port or another checkout the database. A renamed branch keeps its database, and a clone doesn't need `--name` again. With a new `--name`, the old database stays on the server.
- It doesn't create the database; `app.scala start` and `app.scala migrate` do. With a `PG_HOST` on another machine you create it yourself, and `setup` prints its name.
- The main checkout needs no setup. It keeps the port and the database of `.env.sample`.

### How `prune` works

It reads the owners that `app.scala` records (see [Who owns a database](#who-owns-a-database)) and lists the databases whose directory no longer holds a checkout. It drops only what you name, and only from that list; one unknown name and nothing is dropped. A database with an open connection stays. If a checkout was moved rather than removed, run `./scripts/app.scala claim` in its new place instead.

Exit codes: 0 ok, 1 `setup` has no name to use or no free port, or `prune` could not drop something, 2 bad arguments or not the project root.

### What it doesn't do

- It doesn't create or remove worktrees. That is `git worktree add` and `git worktree remove`, or your coding assistant.
- It doesn't separate the buckets, the mail catcher or the other services of the compose stack. All checkouts share them.

## `workspace.scala`

Writes the instructions, skill links and MCP config an assistant needs when it starts in the directory above the backend and its apps, from the `.agents/workspace.md` each of them keeps. The full story is in [workspace.md](workspace.md).

```bash
./scripts/workspace.scala generate               # the root is the parent directory; --root to pick another
./scripts/workspace.scala check                  # exit 1 when the root is out of date
```

Exit codes: 0 written or up to date, 1 `check` found the root out of date, 2 not run from a backend root, or a member file or root entry it cannot work with.

## Template-internal CI workflows

The repo ships six GitHub Actions. `.github/workflows/scala.yml` is the project's own CI (a `lint` job for format check and scalafix, a `build` job for compile and test) — kept on init like any other project file. The other five are **template-internal**: they validate template content and are deleted by `init-project.scala` (along with `scripts/check-links.scala`, which only the link-check workflow uses):

- **`.github/workflows/link-check.yml`** — runs `scripts/check-links.scala` on PRs touching markdown. The script walks every `.md`, extracts `[text](target)` links, verifies internal targets exist (relative paths + `#anchor` heading slugs). Externals + `mailto:` / `tel:` are skipped. Code spans + fenced blocks are stripped first so Scala signatures inside code samples don't trip the regex. It then makes a project with `init-project.scala --keep-docs` and checks the names and links in the docs it keeps.
- **`.github/workflows/script-tests.yml`** — runs on PRs touching `scripts/`, `src/` or the build and formatter settings, since the init, scaffold and architecture checks depend on the app's code too, and the blocks that init removes are in the tests. Six jobs:
  - `compile-scripts` — checks that everything under `scripts/` is formatted with the project's scalafmt config, then compiles every `scripts/*.scala` and runs it with `--help`, which catches dependency drift and a broken entry point. Two module templates are excluded in `.scalafmt.conf`, since a placeholder followed by `:` makes them unparseable as Scala
  - `test-architecture` — runs the architecture map's unit tests, then `./scripts/architecture.scala --strict` on the template, which fails on any warning or unclassified item
  - `test-app-launcher` — runs the unit tests of the launcher and of `feature.scala`: `scala-cli test scripts/app.scala`, `scala-cli test scripts/feature.scala`
  - `run-doctor` — smoke-runs `scripts/doctor.scala`, accepts exit `0` or `1` (CI has no dev stack so doctor's "checks failed" exit is expected; anything else is a real crash)
  - `test-init-project` — `git clone`s the repo into a temp dir, runs `./scripts/init-project.scala Garage-CRM-Backend`, asserts the rename / auction-drop / workflow-cleanup happened, runs `./scripts/architecture.scala --strict` on the result, then the format check, scalafix, the tests and the contract check that the project's own CI runs. Also runs the unit tests of the rename, `scala-cli test scripts/init-project.scala`
  - `test-scaffold-module` — same shape, runs `./scripts/scaffold-module.scala Wine wines`, asserts generated files exist + `WineModule` is wired into `ApplicationLoader`, then `sbt compile`s
- **`.github/workflows/workspace.yml`** — on PRs touching `workspace.scala`, `scripts/workspace/` or `.agents/`, and nightly: runs the generator's unit tests, clones the web and mobile apps' `main` next to the checkout, runs `generate` and `check`, and fails unless both apps are in the generated table. Nightly, because a change in either app can break the workspace without a PR here.
- **`.github/workflows/parallel-work.yml`** — on PRs touching the launcher, `feature.scala`, `checkout/`, `init-project.scala`, `docker-compose.yml` or `.env.sample`, and nightly: makes a project with `init-project`, runs its main checkout and a git worktree side by side on one Postgres, checks what is refused and what `migrate --reset` accepts, then removes the worktree and prunes its database. It also runs the launcher's tests that need a real Postgres.
- **`.github/workflows/site-dispatch.yml`** — on a push to `main` touching `docs/**` or `README.md`, sends a `docs-updated` repository dispatch to `madrileno-dev/madrileno-dev.github.io` so the website rebuilds. Needs the `SITE_DISPATCH_TOKEN` secret (a fine-grained PAT scoped to the site repo, Contents read/write).

All workflows verify template content (our docs, our scripts). A forked project that wants the same auto-checks can re-add a workflow themselves; `doctor.scala` and the other scripts stay on init as user-facing tools. `check-links.scala` goes — without our `docs/` tree it has nothing meaningful to walk.

## File layout

- `init-project.scala` + `init/` — the script + the rename rules and their tests
- `scaffold-module.scala` + `templates/module/` — generator + templates
- `dev-console.scala` — wrapper. The REPL predef is embedded as a string inside the wrapper (top of the file), written to a temp file at launch and passed to scala-cli's REPL. One file, at the cost of no syntax highlighting on the predef section in most editors.
- `doctor.scala` — includes `checkout/` for the port and database checks and `workspace/` for the workspace check
- `mcp-server.scala` — standalone, no companion files
- `architecture.scala` + `architecture/` — entry point (CLI) + the extractor, diff and renderers it includes; `architecture/*.test.scala` are its unit tests (`scala-cli test scripts/architecture.scala`)
- `app.scala` + `app/` — launcher. The decisions (what the pid file and the health check add up to, when to give up, what each command does in each state) are plain functions with munit tests: `scala-cli test scripts/app.scala`
- `feature.scala` + `feature/` — entry point + the names, the ports, the changes to `.env` and what may be pruned; munit tests: `scala-cli test scripts/feature.scala`
- `checkout/` — what a checkout knows about itself and the others of the same project: its git worktrees, the settings in each `.env`, what two of them share, who owns a port and who owns a database. `app.scala`, `feature.scala` and `doctor.scala` include it, and its tests run with the first two. The ones against a real Postgres run only when `CHECKOUT_TEST_PG_PORT` names the port of a server with user and password `postgres`; they create and drop databases there, so give them a throwaway one
- `workspace.scala` + `workspace/` — entry point + reading the members, the `AGENTS.md` block, the MCP config merge and the plan of what to change at the root; munit tests: `scala-cli test scripts/workspace.scala`. `doctor.scala` includes `workspace/` for its check
- `check-links.scala` — standalone; template-only, deleted on init
