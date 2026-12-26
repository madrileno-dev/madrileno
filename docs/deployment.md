# Deployment

Slim by design: a single Docker image built by sbt-native-packager, configured by environment variables, and run wherever you run containers — a single VM with Docker is enough, and k8s, ECS or Nomad work just as well.

The repo doesn't ship infrastructure-as-code, a Helm chart, or a CI pipeline. Those are deployment-target-specific; you bring them. What's here is the bit *every* deployment needs: a reproducible image and a clear list of what to feed it.

## Building the image

sbt-native-packager is enabled in `build.sbt`:

```scala
enablePlugins(JavaServerAppPackaging)
dockerCommands += Cmd("ARG", "BUILD_VERSION")
dockerCommands += Cmd("ENV", "APP_VERSION=$BUILD_VERSION")
dockerRepository := sys.env.get("DOCKER_REPO")
packageName := "madrileno"
Docker / packageName := packageName.value.toLowerCase
dockerBaseImage := "azul/zulu-openjdk:21"
Docker / daemonUser := "noroot"
dockerUpdateLatest := true
```

Two build commands cover the lifecycle:

```bash
# Build the image into the local Docker daemon.
sbt --client "Docker/publishLocal"

# Build and push to the registry pointed at by DOCKER_REPO.
DOCKER_REPO=ghcr.io/your-org sbt --client "Docker/publish"
```

`Docker/publishLocal` names the image after `packageName` in `build.sbt`, in lower case as Docker requires, and tags it with `version` and `latest`. `Docker/publish` is the same plus a push of both tags to `$DOCKER_REPO`.

To stamp the image with a meaningful version (git SHA, semver tag, CI build number), pass it through `BUILD_VERSION`:

```bash
docker build --build-arg BUILD_VERSION=$(git rev-parse --short HEAD) ...
```

`build.sbt` exposes that as the `APP_VERSION` env var inside the running container, which `application.conf` then reads via `version = ${?APP_VERSION}`. Anywhere the app reports its version (logs, OTEL `service.version`), the value is whatever you passed.

## What's in the image

- **Base**: `azul/zulu-openjdk:21`. Production-grade JDK, regular security updates, multi-arch.
- **Daemon user**: `noroot`. The app doesn't run as root.
- **Layout**: native-packager's standard — a launcher script under `/opt/docker/bin/`, named after the project in lower case, JAR + dependencies under `/opt/docker/lib/`, configuration via JVM flags + env vars.
- **Entry point**: that script. Launches the JVM with the project's `Main`.

The image is *not* multi-stage; it's whatever `JavaServerAppPackaging` builds plus the two extra commands for `BUILD_VERSION`. If you want a slimmer base (Alpine, distroless), swap `dockerBaseImage`. If you want a buildkit-style multi-stage build for shrink, drop the native-packager defaults and write your own `Dockerfile` referencing the universal package output (`sbt --client "Universal/packageBin"`).

## Running the image

The container needs environment variables for every `${?VAR}` substitution in `application.conf`. See [configuration.md](configuration.md) for the full list; the production-relevant subset is:

- **App identity** — `APP_ENVIRONMENT=prod`, `APP_VERSION=<git sha>`.
- **HTTP** — `INTERFACE`, `PORT`, `BASE_URL`, `MAX_REQUEST_SIZE`. Bind to `0.0.0.0` inside the container; expose the port via your load balancer, reverse proxy or orchestrator.
- **Postgres** — `PG_HOST`, `PG_PORT`, `PG_DATABASE`, `PG_USER`, `PG_PASSWORD`. Self-hosted or managed (RDS, Cloud SQL, …) — the app only needs a connection. `PG_POOL_SIZE` (default 10) sizes the connection pool; keep instances × pool size under the server's `max_connections`. `PG_ACQUIRE_TIMEOUT`, `PG_STATEMENT_TIMEOUT` and `PG_IDLE_IN_TRANSACTION_TIMEOUT` bound how long a request can wait on the database ([database.md](database.md#connection-pool-and-timeouts)).
- **OpenTelemetry** — `OTEL_*` per [observability.md](observability.md). Point at your real OTLP receiver.
- **Logging** — `LOG_LEVEL` (default `DEBUG`) and `LOGLEVEL_REQUEST_RESPONSE` (default 4, `DEBUG`). With both unset, production logs carry every request, response and partner call with its body, secrets and personal data masked ([masking.md](masking.md)). `LOG_LEVEL=INFO` drops them; `LOGLEVEL_REQUEST_RESPONSE=3` next to it keeps them and drops the other debug lines. Leave `LOG_SHOW_PERSONAL_DATA` unset: it is a dev setting that shows names and emails. `LOG_SHOW_CONTENTS=false` leaves bodies, payloads and SQL values out of logs and traces. Decide with [Logs and traces hold users' data](#logs-and-traces-hold-users-data).
- **Mailer** — `MAILER_HOST`, `MAILER_PORT`, `MAILER_USERNAME`, `MAILER_PASSWORD`, `MAILER_FROM_ADDRESS`, `MAILER_TLS=true`. SES, SendGrid, internal SMTP relay — anything that speaks SMTP. Leave `MAILER_SENDER` unset: its default is `smtp`, and `log` (the dev value) would drop every mail into the log.
- **Auth** — `JWT_SECRET` (real secret; inject from your secrets manager, never bake into the image). `FIREBASE_PROJECT_ID` if you use Firebase login — that's just the project id (not a secret); ID-token verification fetches Google's public certs. Leave it unset to disable Firebase auth.
- **Object storage** — `S3_ENDPOINT`, `S3_REGION`, `S3_BUCKET`, `S3_ACCESS_KEY_ID`, `S3_SECRET_ACCESS_KEY`. Point at real S3 or any S3-compatible store. Leave `OBJECT_STORAGE` unset: its default is `s3`; `disk` (the dev value) writes to the container's filesystem.
- **Admin auth** — `ADMIN_USER`, `ADMIN_PASSWORD`. Gates `/admin/*` (health, jobs UI, mail previews in dev). Strong password.

The dev-stack `.env` is *not* a production template; it's a local-development convenience. For real deploys, generate the env from your platform's secrets store + non-secret config map.

Outside `dev` this is enforced, not just advised. With `APP_ENVIRONMENT` set to `test`, `staging` or `prod`, the app refuses to boot — before it binds the port — if any credential is still a shipped default or empty (`JWT_SECRET`, `FINGERPRINT_SECRET`, `ADMIN_PASSWORD`, and `S3_ACCESS_KEY_ID` and `S3_SECRET_ACCESS_KEY` when `OBJECT_STORAGE` is `s3`), if `JWT_SECRET` or `FINGERPRINT_SECRET` is shorter than 32 characters (both key HMAC-SHA256, and HS256 wants a 256-bit key), if `ADMIN_PASSWORD` is shorter than 16, or if `DEV_AUTH_ENABLED` is on (dev auth mints a session for any email). An empty `JWT_SECRET` would otherwise start and report ready, then fail every login; an empty `ADMIN_PASSWORD` would let anyone in with an empty password. `openssl rand -base64 48` makes a suitable value. The startup error names each offending setting and the env var to override. Only `dev` may run on the stock values.

## Migrations are a separate step

The app does **not** auto-migrate on startup. Run them as a discrete deploy step before rolling out the new image:

```
build image → push image → run migrations → roll out the new version
```

The Docker image ships a second launcher, `bin/migrate-main`, that runs Flyway against the same `PG_*` env vars the app reads. Same image, same Git SHA, same config — schema and code can't drift apart. Run it as a one-shot container (or whatever your platform's equivalent is) gated before the new version rolls out.

Two reasons this is the right separation:

- **Migrations are slow and rare.** Running them on every pod start would slow rollouts and make crash-loop debugging painful.
- **Migrations are dangerous.** Locking, long-running, can fail mid-way. They want a single owner per deploy, not N pods racing.

For zero-downtime rollouts, follow the standard expand/contract dance:

1. Migration that's backwards-compatible with the old code (add column, NOT NULL with default).
2. Deploy new code that uses the new shape.
3. Cleanup migration in a later deploy (drop old column, etc.).

The `CHECK` constraint of an enum column (see [database.md](database.md)) follows the same dance:

- **Adding a case** is two deploys. The first adds it to the enum and the constraint; the second starts writing it. If clients can send the enum, the first rejects the new case in requests. In a single deploy, the version still running can't read the new rows, and neither can the previous image after a rollback.
- **Removing a case** is two. The first stops writing it; the second takes it out of the enum, the rows and the constraint.
- **Renaming a case** is an add, then a removal. In a single deploy, the version still running also writes the old name, which the new constraint rejects.

On a large table, add the constraint as `NOT VALID` and run `VALIDATE CONSTRAINT` in a separate, later migration. Adding it in one step scans the whole table under a lock that blocks reads and writes.

## Rolling back

Rollback is redeploying the previous image. Nothing more is needed, provided the two rules above were followed: migrations ran as their own step, and the migration that shipped with the new code was backwards-compatible. The old code then runs happily against the new schema, so rolling back is a routine deploy rather than a special procedure.

The cleanup migration (step 3) is the one that burns the bridge: once the old column is gone, the old image can't come back. Ship it in a later deploy, after the new code has been in production long enough that you won't want to roll back past it.

What the template doesn't do is undo a migration. If one fails partway, Flyway records it as failed and `bin/migrate-main` refuses to run until it's repaired (`bin/migrate-main info` shows which one). Fix forward: correct the migration, clear the failed row from `flyway_schema_history` (Flyway's `repair`; `MigrateMain` doesn't expose it, so add a subcommand or do it by hand), and run it again. Undo scripts are a Flyway Teams feature and aren't wired here.

## Backups

The state to back up is the Postgres database, plus the object storage bucket if the app stores files (the S3 bucket behind `S3_BUCKET`, or the `uploads` directory with `OBJECT_STORAGE=disk`). A database dump alone restores rows that point at files it doesn't contain. Managed Postgres (RDS, Cloud SQL, …) and S3 have their own snapshots and point-in-time recovery; use those where you have them, and the commands below where you run Postgres yourself or want a portable copy.

```bash
# libpq reads PGPASSWORD, not the app's PG_PASSWORD.
export PGPASSWORD="$PG_PASSWORD"
DUMP=madrileno-$(date +%Y%m%d-%H%M%S).dump

# Dump: custom format, compressed, restorable selectively with pg_restore.
# pg_dump creates the file before it connects, so write elsewhere and keep only a finished dump.
pg_dump --format=custom -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" -d "$PG_DATABASE" -f "$DUMP.partial" && mv "$DUMP.partial" "$DUMP"

# Restore into a new, empty database, then check its schema matches this image's migrations.
createdb -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" madrileno_restored
pg_restore --no-owner --exit-on-error -h "$PG_HOST" -p "$PG_PORT" -U "$PG_USER" -d madrileno_restored "$DUMP"
PG_DATABASE=madrileno_restored bin/migrate-main validate
```

Run the restore as the role the app connects with: `--no-owner` makes the restoring role own every table. If that role can't create databases (common on managed Postgres), have an admin run `createdb -O "$PG_USER" madrileno_restored` instead; on Postgres 16+ an admin that isn't a superuser (the RDS and Cloud SQL master user) first needs `GRANT "$PG_USER" TO <admin>`. The app image has no `pg_dump` and the `postgres` image has no `bin/migrate-main`: run the first three commands where the Postgres client tools are, and `validate` from the app image (`docker run --entrypoint bin/migrate-main <image> validate`). Drop `madrileno_restored` before rehearsing again, or `createdb` and `pg_restore` fail on the copy that's already there.

Against the dev stack, run the same tools inside the compose container: `docker compose exec -T postgres pg_dump --format=custom -U postgres -d madrileno > madrileno.dump.partial && mv madrileno.dump.partial madrileno.dump`, and restore with `docker compose exec postgres createdb -U postgres madrileno_restored` followed by `docker compose exec -T postgres pg_restore --no-owner --exit-on-error -U postgres -d madrileno_restored < madrileno.dump`. Use client tools of the server's major version or newer (the compose file runs `postgres:18`). Restore into a fresh database rather than over the live one, and check the copy before switching the app to it: `validate` fails if the dump is from an older schema than the image expects, in which case run `bin/migrate-main` against it first. It does not fail for a dump newer than the image (Flyway ignores migrations it doesn't know), so restore with the image that took the dump, or a newer one. A backup you have never restored is a guess; rehearse the restore.

## Graceful shutdown

On `SIGTERM` the app drains in-flight requests before exiting — rolling deploys don't cut active connections. This is mostly emergent behavior from cats-effect's resource composition; you don't need to do anything to get it.

What happens, in order:

1. The JVM receives `SIGTERM`, and the app logs `Shutting down: …` with the longest it will take to exit and the limits below.
2. `IOApp.Simple` cancels the main fiber. The cancel propagates through the `Resource.use { IO.never }` in `Main.scala`.
3. `Resource` finalizers run in reverse acquire order. So shutdown is **server → lifecycles → scheduler → background fibers → object store → DB transactor → HTTP client → OTel SDK** — exactly the inverse of how they were started.
4. The Ember HTTP server's release:
   - Stops accepting new connections (new requests get `Connection refused`).
   - Waits up to `http.shutdown-timeout` (default `30s`) for in-flight requests to complete.
   - Any request still in flight after the timeout is force-closed.
   - Before the server's release returns, requests force-closed this way finish their own cleanup: an open transaction rolls back and its connection goes back to the pool. Against a slow database each of those steps is a round trip, so this can run past the drain window.
5. The lifecycles stop, the scheduler stops polling and cancels the tasks it is running, the background fibers stop (among them the Postgres event bus's `LISTEN` loop), the object store closes, the DB transactor closes the connection pool, and the HTTP client closes. Together these get 10 seconds (`releaseTimeout` in `Main.scala`). Against a database that answers slowly they can take far longer: the `LISTEN` loop sends `UNLISTEN`, every connection handed back to the pool is reset, and Skunk closes every prepared statement each pooled connection has cached, one round trip at a time. If they aren't done in time, the app logs `Shutdown gave up waiting 10 seconds …` and moves on; whatever is still open goes away with the process, as with a `kill -9`.
6. The OpenTelemetry SDK's shutdown is called — this flushes pending exporter batches (traces, metrics, logs).
7. Whatever is still running then, the process exits within the drain window plus 15 seconds of `SIGTERM` (Cats Effect's `shutdownHookTimeout`, set from `http.shutdown-timeout` in `Main.scala`): requests that outlived the drain, the 10-second release and the flush all have to fit in that, and whatever doesn't is cut off without a further log line. So when force-closed requests take long to clean up, the step-5 warning may never appear; the `Shutting down: …` line from step 1 is the one to look for.

Configure the drain window with `HTTP_SHUTDOWN_TIMEOUT` (HOCON `http.shutdown-timeout`). Pick something a little longer than your worst-case request — for an app that serves p99 = 5s requests, `30s` is plenty. For long-polling or streaming endpoints, raise it. Whatever sends the `SIGTERM` has a "give the process this long to exit" knob (`docker stop --time`, systemd `TimeoutStopSec`, k8s `terminationGracePeriodSeconds`); set it to a little more than the drain window plus 15 seconds, the longest the process takes to exit — otherwise it'll `SIGKILL` mid-drain.

What's NOT done out of the box:

- **In-flight scheduler tasks** are hard-canceled with the rest of the resource graph (whatever cats-effect cancellation lets them complete). They stay marked as picked until their last heartbeat is `heartbeat-interval` × `missed-heartbeat-limit` old (30 minutes by default) and the scheduler's next dead-execution check hands them out again. If you have long-running tasks that need to checkpoint, they should do so frequently rather than relying on a graceful interrupt.
- **OTel flush** gets whatever is left of the drain window plus 15 seconds after the drain, the force-closed requests and the release; the SDK's own export timeout (`OTEL_BSP_EXPORT_TIMEOUT`, 30 s by default) is already longer, so raising it doesn't help. If you're seeing dropped traces at shutdown, look at what keeps the drain or the release slow.

## Health checks

Two unauthenticated endpoints are meant for probes:

- **Liveness** — `GET /v1/health-check`. Answers 200 with the app's name and version without touching any dependency, so a slow or down database never gets the process restarted.
- **Readiness** — `GET /v1/health-check/readiness`. Answers 200 `{"status":"Up"}` or 503 `{"status":"Down"}` from the last check of Postgres, without touching the database itself. A background loop (`HealthCheckService.readinessLifecycle`) runs `SELECT version()` every 2 seconds on a connection of its own, outside the pool, opened for the check and closed after, and counts it as failed if Postgres doesn't answer within 2 seconds: Postgres not answering, connection refused, no connection slots left. The endpoint answers Down until the first check has finished and when the last Up is more than 6 seconds old, so a stopped loop can't leave it Up. It turns Down within about 4 seconds of Postgres going away, and the change is logged once each way rather than on every check. Because the request only reads that result, the endpoint can be public: however often it is asked, an instance opens one probe connection every 2 seconds. A busy pool doesn't make it 503: requests waiting for a connection are slow, not failing, and taking a loaded instance out of rotation would only move its traffic onto the others. The flip side is that an instance whose pool is stuck for good (a bug that never returns connections) answers 503 to API calls while readiness stays 200; watch `database-unavailable` responses for that. Leave a slot per instance in `max_connections` above instances × pool size. Without that headroom, one extra client (a surge replica during a deploy, a migration job, a `psql` session) makes every instance's probe fail with "too many clients" at the same moment, and all of them leave rotation although their pools still serve traffic. The body carries no error detail; the reason is logged. Point your load balancer's health check or the orchestrator's readiness probe here, so an instance that can't reach its database stops getting traffic and gets it back once it can.

```yaml
livenessProbe:
  httpGet: { path: /v1/health-check, port: 9000 }
readinessProbe:
  httpGet: { path: /v1/health-check/readiness, port: 9000 }
  timeoutSeconds: 2
```

Readiness checks only Postgres. Mail goes out through the scheduler and retries, so an SMTP outage delays mail without stopping requests; it is no reason to take the instance out of rotation. Because every instance shares the database, a database that is down takes them all out of rotation at once: clients then get the load balancer's error instead of the app's 503, which is the same outage either way.

`/admin/health-check` is the deeper check for people: Postgres plus an SMTP connect (reported `Disabled` when `MAILER_SENDER=log`), with latencies and error messages. It sits behind the admin Basic Auth with the rest of `/admin/*`; don't point probes at it.

## Logs and traces hold users' data

Logs and traces show what happened in full: bodies, payloads and SQL values, without secrets and listed personal fields. What remains, such as user ids, IP addresses and free text, is still personal data. Treat both stores like a copy of the production database:

- **Access.** Only people who may read the production database may read the logs and traces. `/admin/*` shows task payloads, so the same goes for `ADMIN_PASSWORD`.
- **Retention.** Set one in your log and trace store, and keep it to days or weeks. Metrics hold no such data and can stay for longer.
- **Deleted accounts.** Deleting an account doesn't touch the lines already written about that person. They go when the retention time is up, so say so in your privacy policy.
- **An outside vendor.** A hosted log or trace store processes your users' data on your behalf. Check its data processing agreement and the region it stores data in.
- **Data that must not be logged**, such as health records: set `LOG_SHOW_CONTENTS=false`, and read [what it covers and what it doesn't](masking.md#leaving-contents-out).

## What this template doesn't ship

Things you'll likely want and need to add yourself:

- **CI pipeline** — `sbt verifyAll` is the gate locally; wire it (or `compile + testFull + scalafmtCheckAll`) into GitHub Actions / GitLab CI / whatever you use. Use `testFull`, not `test` — sbt 2's `test` is cached and can under-run (see [dev-workflow.md](dev-workflow.md)). The stock workflow in `.github/workflows/scala.yml` also runs the suite under coverage instrumentation, fails below the floor in `build.sbt`, and uploads the HTML report as a workflow artifact.
- **Image scanning** — Trivy, Snyk, your registry's own scanner.
- **Deployment manifests** — compose files, Helm charts, Terraform. Too target-specific to live here.
- **Secrets management** — assumes you have one (AWS Secrets Manager, k8s secrets, Vault). The app reads env vars; the secrets system is responsible for getting them there.
- **Blue/green or canary tooling** — orchestrator-level concern.

The image and the env-var contract are stable; the rest is yours to assemble.

## Where to look next

- [configuration.md](configuration.md) — the full env-var contract.
- [observability.md](observability.md) — what to point `OTEL_*` at; what shows up where.
- [database.md](database.md) — migration mechanics.
- [dev-workflow.md](dev-workflow.md) — running migrations locally (`runMain madrileno.main.MigrateMain`) and its `info` / `validate` / `clean` subcommands.
