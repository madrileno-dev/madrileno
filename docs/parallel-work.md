# Working on several features at once

Two or three features can be in progress at the same time, each in a checkout of its own: a git worktree, or a second clone. This page explains what those checkouts share and what they don't. The workflow with a coding agent in each one is in [ai-assisted-dev.md](ai-assisted-dev.md#several-features-at-once-one-agent-each), the options of the commands in [scripts.md](scripts.md#featurescala).

```bash
git worktree add -b invoices ../item-library-invoices
cd ../item-library-invoices
./scripts/feature.scala setup      # a .env with a port and a database of its own
./scripts/app.scala start          # creates the database, migrates, starts the app
```

The main checkout needs none of this. It keeps port 9000, the database from `.env.sample` and `~reStart`.

## What is separate, what is shared

| | |
| --- | --- |
| Source files and branch | separate |
| sbt server, `target/`, `logs/`, `uploads/` | separate, one per directory |
| Port and `BASE_URL` | separate after `setup` |
| Dev database | separate after `setup` |
| Tests | separate: every run starts its own containers, so two suites can run at the same time |
| Compose stack: the Postgres server, Mailpit, OpenObserve, Silo and its bucket | shared |
| `docker-compose.yml` | every branch has its own copy, but there is one stack: `docker compose up -d` on a branch that changed the file recreates the containers for everyone |
| Metals MCP server | serves the checkout it was started in |

The stack is shared because its project name is fixed in `docker-compose.yml`, whatever the directory is called. So `docker compose stop` stops Postgres for every checkout, and `docker compose down -v` deletes the databases of all of them. The settings the containers are created from (`PG_PORT`, `PG_USER`, `PG_PASSWORD`, `MAILER_PORT`, `S3_*`) have to be the same everywhere. `setup` copies them, and `./scripts/doctor.scala` names the ones that differ.

## The port and the `.env`

`setup` writes `PORT`, `BASE_URL` and `PG_DATABASE`, and copies everything else from the main checkout's `.env`, secrets included. The port is between 20000 and 29999 and the first of ten that belong to this checkout.

If a worktree gets its `.env` in another way, such as a plain copy, the launcher notices: `start` and `migrate` refuse a linked worktree that has the main checkout's port or database. When the port is taken, `start` names the directory that the app on it runs in. Don't test against an app of another directory, because it runs that branch's code.

The launcher does these checks, sbt doesn't: `~reStart` and `runMain` use whatever `.env` says. Outside the main checkout, run the app and the migrations through `./scripts/app.scala`. An sbt server that was running before `setup` also keeps the old values until `sbt --client shutdown`.

## Who owns a database

A database that `./scripts/app.scala` creates belongs to the checkout that created it. Another checkout can't migrate or reset it by accident. The database of the main checkout comes from docker compose and has no owner, and so has any database you created by hand. The app works with those as usual, but `migrate --reset` asks you to say first that nobody else uses it:

```bash
./scripts/app.scala claim
```

The rules are in [scripts.md](scripts.md#who-owns-a-database).

Git knows the worktrees of a clone, but not your other clones. A second clone that never ran `setup --name <name>` therefore has the first one's port and database. The port check catches it when both apps run; the shared database shows only once the first clone has claimed it. Run `setup --name` right after cloning.

A new database is empty. `sbt --client "runMain madrileno.main.SeedMain"` adds the demo users.

## Migration numbers

Two branches can both add a `V7` without a conflict in git, because the files have different names. Flyway then refuses to run. The branch that is merged second moves its migration:

```bash
git fetch && git rebase origin/main
git mv src/main/resources/db/migration/V7__invoices.sql src/main/resources/db/migration/V8__invoices.sql
git commit -m "Move the invoices migration to V8"
./scripts/app.scala stop
./scripts/app.scala migrate --reset
git push --force-with-lease        # once the tests pass
```

The rebase rewrites the branch, so one that you pushed before needs the forced push. `--force-with-lease` refuses when somebody else has pushed to it in the meantime.

`migrate --reset` drops everything in this checkout's own database and applies all migrations again. It is needed because the database has already recorded your migration as `V7`. Do this only with a migration that was never applied outside a dev database. One that is on `main` stays as it is, and a fix is a new migration.

Move your migration up also when its number is free but lower than one that was merged in the meantime: Flyway doesn't apply a lower number after a higher one.

Nothing warns you when the other branch was merged after your last test run. On GitHub, turn on "Require branches to be up to date before merging" for `main`. Every PR then runs its tests on top of what was merged before it.

## Finishing

```bash
./scripts/app.scala stop
sbt --client shutdown
cd ../item-library
git worktree remove ../item-library-invoices
./scripts/feature.scala prune                         # lists databases whose checkout is gone
./scripts/feature.scala prune item-library_invoices   # drops the ones you name
```

`git worktree remove` stops when there are changed or untracked files, but it deletes ignored ones without asking, `.env` and `uploads/` among them. The branch stays.

A worktree made by `claude --worktree` is locked while its session is open, and can stay locked after it, for example after `claude -p`. Git then refuses to remove it. When the session is over, run `git worktree unlock <path>` first.

`prune` never drops anything you didn't name, because an owner that is gone can also mean that the checkout was moved. In that case run `./scripts/app.scala claim` in its new place.

## Memory

Every checkout has an sbt server of its own, which `.jvmopts` allows 6 GB, and a test run has another JVM next to it. With three features in progress, run the full suite in one checkout at a time if the machine gets short of memory, and shut down the sbt servers you don't need: the next `sbt --client` starts one again.
