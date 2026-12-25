# Observability

Three signals — **traces, metrics, logs** — all flow through OpenTelemetry to a single OTLP receiver. In dev the receiver is OpenObserve, started by `docker compose up -d`; in production it's whatever OTLP-compatible backend you point the SDK at (Honeycomb, Grafana, Datadog, your own collector). The application doesn't know or care; it talks OTLP.

The integration is wired once in `Main` and threaded through the rest of the app as a `TelemetryContext` given. Most code never touches the SDK directly — the inbound HTTP middleware, outbound HTTP middleware, Skunk's Postgres driver, and the logback OTel appender already cover the common cases.

## TelemetryContext

```scala
final case class TelemetryContext(
  meter: Meter[IO],
  tracer: Tracer[IO],
  underlying: OpenTelemetry,
  masking: Masking,
  fields: LogFields
)
```

- `tracer` and `meter` are otel4s wrappers — cats-effect-friendly, `IO`-typed APIs over the Java SDK. Use these from application code.
- `underlying` is the raw Java SDK. Used when interop demands it (the http4s server middleware and the logback appender both want a Java `OpenTelemetry`).
- `masking` decides what logs, spans and admin pages may show. See [masking.md](masking.md).
- `fields` holds the fields that every log line in a scope carries, such as `user_id`. See [Who a line is about](#who-a-line-is-about).

`Main` constructs one `TelemetryContext` from `OtelJava.autoConfigured[IO]()` and makes it a `given` for the rest of the wiring. Modules accept it the same way they accept any other capability:

```scala
trait AuctionModule {
  given telemetryContext: TelemetryContext
  // …
}
```

Any class that needs spans, meters, or trace-aware logging takes `(using TelemetryContext)` — `LoggingSupport`, `BaseRouter.error`, `Handlers`' exception/rejection paths, `OpenTelemetryTracingBackend`, all of them.

## What telemetry shows

> Show everything except secrets and listed personal fields. Always say who, by user id.

Logs, spans, error texts and `/admin/jobs` follow this one rule. [masking.md](masking.md) has the lists, what each channel shows, how to add a field and what still gets through.

## What's instrumented automatically

You don't need to call `tracer.span(...)` for these — the middleware does it.

| Layer                                | What ships                                                                                       |
| ------------------------------------ | ------------------------------------------------------------------------------------------------ |
| **Inbound HTTP** (http4s server)     | `ServerMiddleware` produces a span per request and `OtelMetrics` produces request-count/duration histograms. Configured in `Main`. |
| **Outbound HTTP** (sttp)             | `OpenTelemetryTracingBackend` + `OpenTelemetryMetricsBackend` wrap the shared `httpClient`. Every external API call is a child span and contributes to outbound HTTP metrics. |
| **Postgres** (Skunk)                 | `PgTransactor.resource(...)(using TracerProvider[IO], MeterProvider[IO])` — Skunk's built-in otel4s integration emits one `CLIENT` span per statement and a `db.client.operation.duration` histogram. See [Postgres query telemetry](#postgres-query-telemetry). |
| **Logs**                             | `OpenTelemetryAppender` (configured in `logback.xml`) ships every logback event as an OTLP log record. `OpenTelemetryAppender.install(otel.underlying)` connects the appender to the SDK in `Main`. |

Net result: with no instrumentation in your code, you already get one span per inbound request, child spans for every outbound call and every DB query, latency/error metrics on the HTTP boundary, and structured logs correlated by trace-id. Add `(using TelemetryContext)` and call `tracer.span(...)` only when you want extra granularity.

## Per-request span enrichment

`ApplicationLoader.routes` adds `app.user.id` to the inbound HTTP span on the authenticated branch:

```scala
onSuccess(telemetryContext.tracer.currentSpanOrNoop.flatMap(
  _.addAttribute(Attribute("app.user.id", auth.userId.toString))
)) { … }
```

`currentSpanOrNoop` returns the active span (or a no-op if none). The attribute lands on the request's root span, which means traces search and group-by both work — pull every trace from a user, or aggregate latency per user when a single account complains.

Use the same pattern when you want a request-wide attribute on the active span — workspace ID, feature flag, request source. Anything cheap to compute and high-cardinality-but-bounded (i.e. per-user / per-tenant, not per-request-body). Keep the `app.*` namespace prefix for app-specific attributes; OTel reserves the unprefixed names for its semantic conventions.

## Trace-id correlation

Every log line includes the active trace context — `trace_id` / `span_id` / `trace_flags` — via logback's MDC:

```
%d{"yyyy-MM-dd HH:mm:ss.SSS"} %-5level %thread %logger{36} - [trace_id=%X{trace_id:--} span_id=%X{span_id:--} trace_flags=%X{trace_flags:--} user_id=%X{user_id:--}] %msg%n
```

These are the field names the OTel Logs Data Model defines as the canonical correlation keys, so OpenObserve / Grafana / Datadog / Honeycomb auto-link logs to traces without extra configuration. (The W3C `traceparent` header is the wire format for HTTP propagation — different shape, different audience; we keep that one for outbound HTTP response headers, see below.) The `:--` is logback's default-value syntax — lines logged outside any trace context render `trace_id=-` instead of an empty `trace_id=`.

`LoggingSupport.logger` adds the MDC context before the underlying logger fires. Using a logger that closes over a `TelemetryContext`:

```scala
class AuctionService(...)(using TelemetryContext) extends LoggingSupport {
  def closeAuction(id: AuctionId): IO[Unit] =
    logger.info(s"Closing auction $id") *> …
}
```

The `info` call internally does:
1. `tc.tracer.currentSpanOrNoop.map(_.context)` — fetch the currently-active `SpanContext` from the otel4s `traceScope` (a `Local[IO, Context]` backed by an IOLocal holding the Java OTel `Context`). `tracer.currentSpanContext: F[Option[SpanContext]]` reads from the same `Local` per the otel4s source — both should produce equivalent results here. We use `currentSpanOrNoop` because it returns a `Span[F]` we can also pull attributes from when needed.
2. Build a `Map("trace_id" -> .traceIdHex, "span_id" -> .spanIdHex, "trace_flags" -> .traceFlags.toHex)` — skipped when the context is invalid (no active span, e.g. a noop tracer in tests).
3. Hand that map to log4cats as the structured context.
4. log4cats writes those keys into the SLF4J MDC.
5. The MDC values land in the log line via the `%X{...}` pattern *and* are captured as OTLP log-record attributes by `OpenTelemetryAppender` (`<mdcAttributesIncluded>*</mdcAttributesIncluded>`).

`ApplicationLoader.routes` also snapshots the trace context at routes entry and threads it into the `logAction` used by `logRequest` / `logResult`. The inbound-request log line is logged within the middleware's scope so the live read works; the response log line fires during response-body materialization, after the middleware's `Resource.use` has unwound and the trace IOLocal has reverted — at that point the snapshot is the only source. `LoggingSupport.propagateContext` merges `snapshot ++ live` (RHS wins), so nested spans still get their own `span_id` when live context is present.

Three knock-on effects:

- **Console/file logs include the trace context.** Grep a log line, get `trace_id=…`, jump straight to the trace in OpenObserve.
- **OTLP log records carry the trace context too.** OpenObserve renders logs and traces side-by-side because the three correlation fields land as attributes on every record — the names match what the backend expects.
- **Errors include the trace ID in the response body.** `BaseRouter.error` and `Handlers` populate the `Error.instance` URI as `trace-id:<hex>`. A frontend or curl user looking at a 500 can paste that into OpenObserve.

For outbound HTTP, the `traceparent` W3C header is still injected via `tracer.propagate(Headers.empty)` (see `ApplicationLoader.routes`) so downstream services can resume the trace.

### Who a line is about

`ApplicationLoader.routes` runs the authenticated part of the route tree in `telemetryContext.fields.scope(Map("user_id" -> …))`. `LoggingSupport.logger` adds the fields of the current scope to the MDC, so services and repositories don't log the user themselves: every line after the sign-in check has `user_id=…`, down to the response line. The request line of a request without a body comes before that check; find it by `trace_id`. Lines of signed-out requests, tasks and background loops have `user_id=-`; a task that works on behalf of a user should say which one in its message.

Use `fields.scope` for anything else that a whole unit of work shares, such as a tenant. A scope replaces the fields of the one around it.

There's a non-tracing variant for callers who don't have a `TelemetryContext`: `loggerWithoutTracing`. Use it sparingly — anything in a request path or task should have the context. `Main.reportFailure` is one such place: an error in a fiber that nobody waits for ends up there, and it is logged as an ERROR, or as a WARN when the fiber only lost its database connection.

### Which level a line gets

| Level | Meaning | Examples |
| ----- | ------- | -------- |
| `ERROR` | Someone has to act: nothing in the app will fix it. | A task or an outbox delivery given up on, an unexpected 500, a sign-in provider that can't be reached |
| `WARN`  | Something is degraded and the app is still coping, or a request looks like abuse. | A task that will be retried, a lost connection being re-established, a replayed refresh token |
| `INFO`  | A normal event worth finding later, client mistakes included. | An auction closed, a refused login, a caller over a rate limit |
| `DEBUG` | Routine detail. | An expired bearer token, request and response lines |

A problem that repeats, such as a lost connection retried every second, is logged when it starts, every five minutes while it lasts, and when it is over. `OutageLog` keeps that state: call `failed` with the error and `recovered` after a success. A new kind of error during the same outage is logged at once. A loop that depends on the database logs a `DatabaseUnavailable` as `WARN`, since it passes, and any other error as `ERROR`.

## Postgres query telemetry

`PgTelemetry.config` in `utils/db/transactor` builds the Skunk `TelemetryConfig` the pool uses. The choices it makes:

- **One span per statement.** Skunk's protocol spans (parse, bind, execute, read, decode) are off. A query shows up as a single `CLIENT` span under the request that ran it, with `db.query.text` holding the parameterised SQL (`$1`, `$2`, not values). Skunk only records the text of a statement that has bind parameters; for the rest (`count`, `list`, `SELECT version()`) the analyzer passes the text through, but only when it recognised the statement as a `SELECT`/`INSERT`/`UPDATE`/`DELETE`. That is safe because every `#${…}` interpolation in the codebase splices a table or column name, never a value — keep it that way, or the text of that statement ends up in the trace store. Transaction control (`BEGIN`, `COMMIT`, `ROLLBACK`, `SAVEPOINT`) and `LISTEN` are named by their keyword, so the cost of a transaction is visible in the trace. Anything else gets neither a name nor text. Skunk's pool runs `UNLISTEN *` and `RESET ALL` every time a session is returned; `PgTransactor` releases sessions inside `tracer.noopScope`, so that housekeeping never shows up as spans (it still counts in the duration histogram). `PgTransactor.notify` sends the payload through a parameterised `pg_notify` rather than skunk's `NOTIFY` literal, so an event payload is a bind parameter like any other. Pool spans are off too.
- **Spans are named `VERB table`.** `QuerySummary` derives a low-cardinality summary from the SQL — `SELECT task`, `UPDATE refresh_token`, `INSERT outbox` — and Skunk uses it as the span name and as `db.query.summary`. Because the summary is also the dimension on `db.client.operation.duration`, you get a per-query latency histogram without naming anything by hand. A CTE is named after its final statement; a statement the regex can't place keeps Skunk's generic label. For a hot query that deserves its own name, call `.withQuerySummary("...")` on the `Query` or `Command` — the scheduler's pick query does this (`scheduler.pick`), and an explicit summary always wins over the derived one.
- **Bound values are on the span,** as `db.query.parameter.0` and so on, so a slow query can be replayed with `EXPLAIN ANALYZE` from its span alone. They are also in the text of a failed statement's error. `LOG_SHOW_CONTENTS=false` [leaves them out](masking.md#leaving-contents-out). Columns marked `.redacted` show `?` in both places; [masking.md](masking.md#adding-a-field) says which columns need the mark. The filters in `SqlPredicate` use the column's own codec, `like` included, so searching a masked column doesn't show what was searched for. In hand-written SQL, bind with `${XTable.column.c}` rather than `$text` for the same reason.
- **The idle scheduler poll is silent.** `Scheduler` runs its `pickAndMark` query inside `tracer.noopScope`, so an idle instance does not emit a root trace every polling interval. Task executions start after that scope ends, so a picked task still gets its `scheduler.execute` root span with its own queries and heartbeat updates underneath. Metrics are unaffected by tracer scope — `scheduler.pick` still shows up in the duration histogram, which is where you would notice the task table bloating.
- **The readiness check is silent too.** `HealthCheckService.readinessLifecycle` runs its Postgres probe every 2 seconds inside `tracer.noopScope`, for the same reason. The probe from `/admin/health-check` runs under that request's span and is traced as usual.
- **Task payloads are on the execution span.** `task.payload` on a `scheduler.execute` span is the payload as JSON, without secrets, personal data and the task's `maskedFields`, as in `{"to":"REDACTED","subject":"REDACTED",…}` for a mail. A payload the task can't read is shown the same way, next to the error that names the place it stopped at. If the payload's encoder throws, the task still runs and the attribute holds only the exception type, as in `<encoder threw java.lang.IllegalStateException>`. The full payload is in the row in `scheduled_task` until the task completes.
- **Event payloads are shown the same way.** An outbox delivery adds `outbox.event_type` and `outbox.payload` to its `scheduler.execute` span, and `EventBus.publish` adds an `event_bus.publish` event with the channel and the payload to the span that publishes.
- **Task executions link back to the request that scheduled them.** `SchedulerClient` stamps the current span context onto the task row as a W3C `traceparent` (`trace_parent` column), and `scheduler.execute` adds it as a span link. The execution stays its own root trace, since it runs minutes or retries later, but the trace view can jump from the request to every task it enqueued and back. A task scheduled from inside another task, or re-enqueued by the recovery pass, links to that execution or `outbox.recover` span instead, so chains of work stay navigable. Only rows scheduled outside any span, such as startup registrations, carry no link.
- **Maintenance passes are named.** The outbox recovery pass runs under an `outbox.recover` root span carrying `outbox.opened` and `outbox.reenqueued`, and the scheduler's sweep for stale executions and rows of unregistered tasks under `scheduler.sweep` carrying `scheduler.revived` and `scheduler.unresolved_deleted`. Both run on a timer and are usually no-ops, so a bare `SELECT outbox_delivery` root would tell you nothing; the parent span says why the queries ran and whether the pass found anything.

Traces answer "which query was slow in this request". For "which query is slow overall", enable `pg_stat_statements` on the database; the two are complementary.

## Manual spans

When you want a span around a non-trivial chunk of work — a multi-step operation, a CPU-bound parse, anything that's worth a row in the trace — use `tracer.span`:

```scala
tc.tracer.span("AuctionService.closeAuction").use { span =>
  for {
    _ <- span.addAttribute(Attribute("auction.id", id.toString))
    auction <- repo.find(id)
    _ <- /* … */ IO.unit
  } yield ()
}
```

`Resource[IO, Span[IO]]` semantics — opening the span starts it, the `use` block runs in its scope, and the span closes (with its end timestamp set) when the block finishes or fails. Errors flowing through the `use` block automatically tag the span as failed.

Don't wrap *everything*. Lots of small spans inflate trace size and slow down the UI. Span the work you'd want to debug latency on; leave trivial calls inside their parent span.

`tracer.currentSpanOrNoop.map(_.context)` returns the current `SpanContext` (or one with `isValid == false` when no span is active) — useful when you want the trace ID for a log line or response header. `tracer.currentSpanContext: F[Option[SpanContext]]` reads from the same underlying `Local[F, Context]` and is fine to use too; pick whichever shape fits the call site.

## Manual metrics

Less common, but the API is symmetric. From a `(using tc: TelemetryContext)` scope:

```scala
counter <- tc.meter.counter[Long]("auction.bids.placed").create
// later
counter.inc(Attributes(Attribute("currency", currency.code)))
```

Histograms, gauges, observable instruments — all on the otel4s `Meter[IO]`. The SDK exports them via OTLP on the same connection used for traces and logs.

If you find yourself making a counter for "thing happened" alongside a `logger.info("thing happened")`, that's usually a sign you wanted a counter all along — log lines are expensive, metrics are cheap, and the dashboard is more informative than a grep.

## Route classification

Span names from the http4s middleware default to the URI path. That's terrible for trace search: `/auctions/abc-123-uuid/bids` and `/auctions/def-456-uuid/bids` would be two different operations.

`Main` configures a `RouteClassifier` that normalizes UUIDs and integer IDs in URL segments:

```scala
override def classify(request: RequestPrelude): Option[String] =
  request.uri.path.segments.foldLeft("") { (acc, seg) =>
    if (seg.encoded.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-…$")) acc + "/{uuid}"
    else if (seg.encoded.forall(_.isDigit))                       acc + "/{id}"
    else                                                          acc + s"/${seg.encoded}"
  }
```

The pattern is naive but fits the project's path conventions. If you start using slug-like identifiers (`/users/foo-bar-baz`) extend the matcher; otherwise every slug ends up its own span name.

## Request and response log lines

`logRequest` / `logResult` in `ApplicationLoader.routes` write one line per request and one per response at `logging.loglevel-request-response` (default 4, `DEBUG`), bodies included. Each line is masked by the rules of [masking.md](masking.md) before it reaches the logger: header, query, JSON and form values under a listed name render as `REDACTED`, and multipart and binary bodies render as their size. A JSON body cut at the log limit is closed at the last well-formed point, with the masking applied before the cut.

`SecretsStayOutOfLogsSpec` and `PersonalDataStaysOutOfLogsSpec` run the real route tree at debug level and fail when a credential, a name or an email shows up in any line, including when the cut lands in the middle of one.

## Headers and query on spans

`Main.spanData` tells `ServerMiddleware` to put the path, the query and the headers of each request on its span. Paths and queries go through `Masking`. Headers go through http4s's allow-list of harmless headers, without `From`, `Referer` and `Location`, which can hold an address or a URL with a token in it.

## Logback config

`logback.xml` has three appenders:

- **Console** — `trace_id` / `span_id` / `trace_flags` / `user_id` in the pattern; what you read during dev.
- **File** — `logs/madrileno.log`, rolling daily / 64MB / 28 days. Local debugging only; production should rely on the OTLP shipping path instead.
- **OpenTelemetry** — `OpenTelemetryAppender` from `opentelemetry-logback-appender-1.0`. `<mdcAttributesIncluded>*</mdcAttributesIncluded>` so MDC keys (the three trace fields, `user_id`, plus anything else callers stash) become OTLP log attributes; `<captureExperimentalAttributes>true</captureExperimentalAttributes>` adds thread name, logger name, and similar metadata.

Root level defaults to `DEBUG`, override with `LOG_LEVEL` (env). Per-logger overrides go in `<logger name="..." level="..."/>` — there's a `WARN` for `org.apache.hc` to silence Apache HttpClient noise.

### Runtime log level toggling — `/admin/loggers`

Gated by the same admin Basic-Auth as `/admin/jobs.html`. Useful for cranking a logger to `DEBUG` during an incident without redeploying, then restoring afterwards.

```bash
# List all configured loggers (effective vs configured level for each)
curl -u admin:admin http://localhost:9000/admin/loggers

# Inspect one logger
curl -u admin:admin http://localhost:9000/admin/loggers/madrileno.auth.services.AuthenticationService

# Crank it to DEBUG
curl -u admin:admin -X POST -H 'Content-Type: application/json' \
  -d '{"level":"DEBUG"}' \
  http://localhost:9000/admin/loggers/madrileno.auth.services.AuthenticationService

# Restore (clear the override; inherit from parent)
curl -u admin:admin -X POST -H 'Content-Type: application/json' \
  -d '{"level":null}' \
  http://localhost:9000/admin/loggers/madrileno.auth.services.AuthenticationService
```

The DTO distinguishes `configuredLevel` (`null` when inherited) from `effectiveLevel` (what's actually applied after the parent-chain walk). Levels: `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, `OFF`. The root logger is addressable as `ROOT`. Unknown loggers return 404 — Logback only knows about a logger after something has named it (in code or `logback.xml`), so you can't preemptively crank one that hasn't logged yet; trigger it once first.

Changes are in-memory only — they revert on restart. Use `<logger>` entries in `logback.xml` for persistent overrides.

### Stuck-process diagnosis — `/admin/threaddump`

Same Basic-Auth gate. Answers "what is this process actually doing right now?". Two sections in one JSON payload:

```bash
curl -u admin:admin http://localhost:9000/admin/threaddump | jq
```

- **`jvmThreads`** — a Spring-Actuator-shaped dump from `ThreadMXBean.dumpAllThreads(...)`: every JVM thread with its state, daemon flag, blocked/waited counters, lock info, and full stack trace. Useful for non-fiber threads — the Netty event loop, the Skunk pool, the scheduler, the otel exporter, the blocking pool. In a cats-effect app the compute workers will almost always show up as `WAITING` parked in `LockSupport.park`; that's normal idle state, not a deadlock.

- **`fibers.workers`** — the cats-effect live fiber snapshot grouped per compute worker. Each entry: `workerThread` (the JVM thread name), `workerIndex`, and the list of fibers (`{id, state, trace}`) currently queued or running on that worker.

- **`fibers.external`** — fibers that are not bound to a worker: suspended on a `Deferred.get`/`Sleep`/`Semaphore`/etc., or running on an external `evalOn` executor. This is where most blocked work shows up.

Fiber traces are populated from cats-effect's internal trace ring buffer. The mode is controlled by the `-Dcats.effect.tracing.mode` system property:

| Mode | Effect |
| ---- | ------ |
| `none` | No traces. `trace` arrays in the response are empty. Lowest overhead. |
| `cached` (default) | Async-boundary frames captured. Enough to see where each fiber is suspended. Small overhead. |
| `full` | Every operation traced. Most useful, highest overhead — don't use in steady-state prod. |

Taking the fiber snapshot can race a compute worker that is handing off to a blocking call; cats-effect clears that worker's fiber bag during the handoff and the snapshot fails with a `NullPointerException`. The router retries the snapshot a few times with a short pause; only if every attempt loses the race does the request fail. The JVM thread dump is not affected.

For 3am debugging a stuck endpoint: hit `/admin/threaddump`, scan `fibers.workers` for `RUNNING` fibers (what's the compute pool actually doing), then scan `fibers.external` for `WAITING` fibers grouped by what they're parked on (usually a `Deferred.get` you forgot to complete).

### Memory-leak diagnosis — `/admin/heapdump`

Triggers an HPROF heap dump via `HotSpotDiagnosticMXBean.dumpHeap(...)`. Same admin Basic-Auth. Written to a server-side path — **not** streamed in the response, because heap dumps can be multi-GB and an HTTP connection in flight for a few minutes is a fragile delivery mechanism.

```bash
# Default: live-only (reachable objects), auto-named under $TMPDIR
curl -u admin:admin -X POST http://localhost:9000/admin/heapdump

# Include unreachable / not-yet-collected objects (useful for "what was just freed?")
curl -u admin:admin -X POST 'http://localhost:9000/admin/heapdump?live=false'

# Custom path
curl -u admin:admin -X POST 'http://localhost:9000/admin/heapdump?path=/var/dumps/leak-investigation.hprof'
```

Response:

```json
{
  "path": "/tmp/madrileno-heap-2026-05-31T13-45-22-12345.hprof",
  "sizeBytes": 124857600,
  "liveOnly": true,
  "tookMillis": 412
}
```

Operator workflow: hit the endpoint → `scp` the file off the host → open in Eclipse MAT, VisualVM, or `jhat`. MAT is the most capable for leak suspect analysis; VisualVM is friendlier for casual browsing.

Errors:

- **409 `heapdump-file-exists`** — `HotSpotDiagnosticMXBean.dumpHeap` refuses to overwrite. Pick a different `path=` or delete the existing file.
- **501 `heapdump-not-supported`** — the JVM doesn't ship `com.sun.management.HotSpotDiagnosticMXBean`. HotSpot does; some embedded JVMs don't. You'll almost never see this in practice.
- **500 `heapdump-write-failed`** — out of disk, permission denied, etc. Message carries the underlying `IOException`.

Cost: writing the hprof is `IO.blocking` (synchronous JNI write that streams the whole heap to disk). A few hundred ms for a small heap, tens of seconds for a multi-GB heap. The HTTP request holds the connection open for the duration — for very large heaps the client may time out; `scp` and inspect `/tmp` directly if that happens.

## Outbound-HTTP request/response logging

sttp's `LoggingBackend` in the shared `httpClient` writes through `OutboundLog`: one line per request and one per answer, with the method, URL, status, duration, headers and body, masked like everything else. Both lines have the level in `logging.loglevel-request-response`, whatever the status: a 404 from a partner is an answer, and the gateway decides whether it is a problem. A call that gets no answer at all is one warning with the exception. Bodies that aren't text appear as their type, as in `<image/png>`.

To leave out the bodies or headers of one call, for example a download, set sttp's `loggingOptions` on the request.

## Configuration

Everything is `OTEL_*` environment variables — see `.env.sample`:

```
OTEL_SDK_DISABLED=true     # the stock .env keeps telemetry off; false once OpenObserve runs (docker compose --profile full up -d)
OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
OTEL_EXPORTER_OTLP_HEADERS="authorization=Basic …"
OTEL_SERVICE_NAME="madrileno"
OTEL_EXPORTER_OTLP_TRACES_ENDPOINT="http://localhost:55080/api/default/v1/traces"
OTEL_EXPORTER_OTLP_METRICS_ENDPOINT="http://localhost:55080/api/default/v1/metrics"
OTEL_EXPORTER_OTLP_LOGS_ENDPOINT="http://localhost:55080/api/default/v1/logs"
```

`OtelJava.autoConfigured[IO]()` reads these directly — the app code doesn't parse OTLP config. `OTEL_SDK_DISABLED=true` disables telemetry entirely: the stock `.env` ships that way because the default dev stack has no OTLP receiver and an exporter with nowhere to send fills the log with retries. It's also what you want in load tests where you don't want to measure the exporter.

`OTEL_SERVICE_NAME` does double duty: the autoconfigured SDK uses it for the resource `service.name`, and `application.conf` also feeds it into `app.name`, which names the OTel instrumentation scope. So it's the single knob for the service's identity — set it per deployment and both follow.

`build.sbt` adds `-Dotel.java.global-autoconfigure.enabled=true` so the autoconfigure module activates on startup.

The OpenObserve container in `docker-compose.yml` listens on `localhost:55080`; the unusual signal-specific endpoints are because OpenObserve requires the org segment in the path, which the OTLP SDK only allows when each signal has its own endpoint.

For production, point at your real backend:

```
OTEL_EXPORTER_OTLP_ENDPOINT=https://api.honeycomb.io
OTEL_EXPORTER_OTLP_HEADERS="x-honeycomb-team=your-key"
```

(Real OTLP receivers accept the unified endpoint without the per-signal paths, so the simpler form works.)

## OpenObserve in dev

`docker compose --profile full up -d` starts it; set `OTEL_SDK_DISABLED=false` in `.env` and restart the app. Open `http://localhost:55080`, log in with `root@example.com` / `Complexpass#123`. Tabs:

- **Logs** — every log line that went through the OpenTelemetry appender. Filter by trace ID, level, MDC keys.
- **Traces** — span tree per request. Click an inbound HTTP span and you see the DB queries, outbound calls, custom spans inside.
- **Metrics** — http4s request count/latency, sttp outbound, Skunk pool stats. Build dashboards or ad-hoc PromQL queries.

The auth header in `OTEL_EXPORTER_OTLP_HEADERS` is base64 of the same login. Don't ship that.

## Where to look next

- [http.md](http.md) — `BaseRouter.error` shows how spans surface trace IDs in error bodies.
- [database.md](database.md) — Skunk's tracer/meter wiring; per-query spans in OpenObserve.
- [external-apis.md](external-apis.md) — outbound HTTP layering; every gateway call is a child span.
- [scheduler.md](scheduler.md) — task executions get spans from the same machinery; useful for diagnosing why a recurring task slowed down.
