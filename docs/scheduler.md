# Scheduler

The scheduler is a Postgres-backed task queue that runs alongside the application. It picks tasks off a table, runs them with a per-task heartbeat, retries on failure with exponential backoff, and cleans up after itself.

The design is inspired by [kagkarlsson/db-scheduler](https://github.com/kagkarlsson/db-scheduler) — same shape (single table, FOR UPDATE SKIP LOCKED for picking, optimistic-versioned updates, heartbeat + dead-execution recovery), reimplemented in Scala on top of skunk and cats-effect. If you've used db-scheduler in a JVM project, the mental model carries over.

It does three jobs:

- **Recurring** — run something on a schedule (cron, fixed rate, fixed delay).
- **One-time** — run something once in response to an event ("analyze this image", "send this email").
- **Custom** — run on a dynamic schedule the task itself decides.

Everything goes through the same loop, the same retry policy, and the same admin UI.

## The model

```
                              ┌────────────────────────────────────────────┐
                              │  scheduled_task table (Postgres)           │
                              │   one row per scheduled task instance      │
                              │   stores: payload, schedule, scheduledAt,  │
                              │           heartbeat, version, failures     │
                              └────────────────────────────────────────────┘
                                              │
                                              │ pickAndMark (skip-locked)
                                              ▼
   ┌────────────────────────────────────────────────────────────────────┐
   │  Scheduler.run(...)  ←  registered tasks come from oneTimeTasks    │
   │                          / recurringTasks / customTasks providers  │
   │                                                                    │
   │  loops:                                                            │
   │    pollLoop          - reserve permits, pick due rows, dispatch    │
   │    heartbeatLoop     - per running task, every heartbeatInterval   │
   │    sweepLoop         - revive rows whose heartbeat went stale,     │
   │                        delete old rows of unregistered tasks       │
   └────────────────────────────────────────────────────────────────────┘
                                              │
                                              ▼
                                  task.execution(task) :
                                       success → reschedule or remove
                                       failure → backoff retry
```

The scheduler is just an `IO` running on the same JVM as the application. There's no dedicated worker pool, no separate process. `Main` constructs it from the `transactor` and `SchedulerConfig`, then `scheduler.run(...)` is wired into the resource graph alongside the HTTP server.

## The three task types

Every task type uses the same `Task[A]` underneath. The `A` is the task's payload, encoded to JSON and stored in the row.

```scala
// Recurring: runs on a schedule. Re-registered on every startup if not present.
val closeExpiredAuctionsTask: Task[Unit] =
  Task.recurring("close-expired-auctions", Schedule.Cron(CronExpression.unsafeParse("0 * * ? * *"))) { _ =>
    // runs once per minute at second 0
    Clock[IO].realTimeInstant.flatMap { now =>
      transactor.inSession {
        auctionRepository
          .listExpired(now)
          .flatMap(_.traverse_(id => schedulerClient.scheduleIfNotExists(closeAuctionTask.instance(id.toString, id))))
      }
    }
  }

// One-time: enqueued in response to an event. Removed after success.
val analyzeImageTask: OneTimeTask[AuctionImageId] =
  Task.oneTime(TaskDescriptor[AuctionImageId]("analyze-auction-image"))(task =>
    analyze(task.payload)
  )

// Custom: caller decides when to run next via the return value.
val checkPriceTask: CustomTask[ProductId] =
  Task.custom(TaskDescriptor[ProductId]("price-check")) { productId =>
    checkPrice(productId).map(nextScheduleAt)
    // returns Schedule.NextAt(at, payload) to reschedule, or () to stop
  }
```

The recurring task above schedules one task per auction instead of closing them in a loop. An auction that can't be closed then fails alone, with its own retries and its own row in `/admin/jobs`.

A `OneTimeTask[A]` knows how to be instantiated for a specific payload — `task.instance("instance-id", payload, at = ?, priority = ?)`. The instance id makes scheduling idempotent: the scheduler de-duplicates rows on `(taskName, instance)`.

## Schedules

Recurring tasks use one of:

| Schedule                                              | Behaviour                                              |
| ----------------------------------------------------- | ------------------------------------------------------ |
| `Schedule.RecurringWithFixedRate(every, initialDelay)` | Anchored to the previous `scheduledAt + every`. If a run slips so that target is already past, the next run is rescheduled to `now + every` instead — slips don't cause a backlog of rapid re-runs. |
| `Schedule.RecurringWithFixedDelay(after, initialDelay)`| Anchored to the previous run's completion time. Always exactly `after` apart, regardless of run duration. |
| `Schedule.Cron(expression)`                            | Cron expression (quartz-style: 6 fields, seconds first). Next run is computed by the expression after each completion. |

`fixedRate` is for "do something every minute on the minute"; `fixedDelay` is for "do something at most once a minute, with a gap"; cron is for any non-trivial wallclock pattern. Both fixed-rate and fixed-delay take an optional `initialDelay` so the first run after registration isn't immediate.

One-time tasks default to `Schedule.Once` (run as soon as a permit is available). Pass `at = Some(instant)` to `OneTimeTask.instance(...)` to defer the first run to a specific time — internally that becomes `Schedule.OnceAt(at)`.

## Scheduling tasks

Scheduling a task inserts its row, so it is a database operation like a repository method and runs in the session or transaction around it:

```scala
class SchedulerClient(...) {
  def schedule[A](task: Task[A]): DB[Boolean]                             // needs a session
  def scheduleIfNotExists[A](task: Task[A]): DB[Boolean]                  // needs a session
  def scheduleTransactionally[A](task: Task[A]): DBInTransaction[Boolean] // needs a transaction
}
```

`schedule` overwrites the payload and the run time of a row that is waiting under the same instance id. `scheduleIfNotExists` leaves the row alone and returns `false`. Use it for work that something finds again and again, such as the expired auctions above: `schedule` would undo the retry delay of a failing task every minute.

Inside `inTransaction` all of them commit and roll back with the surrounding work. Use `scheduleTransactionally` when the enqueue must be atomic with it: the code then compiles only in a transaction. The image commit flow is the canonical example:

```scala
transactor.inTransaction {
  for {
    _ <- auctionImageRepository.save(image)
    _ <- schedulerClient.scheduleTransactionally(
           analyzeImageTask.instance(s"analyze-${image.id}", image.id)
         )
  } yield ()
}
```

If the row insert and the task enqueue must succeed together (or fail together), they belong in one `inTransaction`. If there is nothing to be atomic with, run it in a session: `transactor.inSession(schedulerClient.schedule(task))`.

## How execution works

The poll loop runs forever in the background:

1. **Reserve permits** up to `concurrency` (default 10) from a semaphore — caps how many tasks run in parallel. When all are taken, the loop goes on as soon as one is free; it waits for the polling interval only when it found fewer due rows than it had room for.
2. **Pick rows** with `SELECT … FOR UPDATE SKIP LOCKED LIMIT n` so multiple scheduler instances don't race for the same row.
3. **Mark picked rows** with the scheduler's name and a heartbeat timestamp.
4. **Dispatch** each row to a fiber: start a heartbeat loop in the background, then call `task.execution(task)`.
5. **On success**, reschedule (recurring/custom) or remove (one-time).
6. **On failure**, increment `consecutiveFailures` and schedule a retry at `min(retryBaseDelay * retryBackoffRate^(failures-1), retryMaxDelay)` from now. Default: 30s, 45s, ~67s, …, capped at 1h.
7. **Release the permit** so the next poll can fill it.

Heartbeats keep a row's "this scheduler is working on it" lease alive. The dead-execution loop runs every `heartbeatInterval * 2` and revives any row whose heartbeat is older than `heartbeatInterval * missedHeartbeatLimit` (default 5min × 6 = 30min). Revived tasks go back to the pool to be picked up by some scheduler — this is what makes the scheduler crash-tolerant.

## Priority

Each task has a `priority: Short` (default `Task.DefaultPriority = 0`). When the poll loop picks rows, it orders by `priority DESC, next_execution ASC` — higher-priority due-now rows go first, then by FIFO of due time within the same priority. Use a higher number when a task should jump the queue (user-facing operations) and a lower one for background sweeps that can wait.

```scala
analyzeImageTask.instance(s"analyze-$id", id, priority = 100)
```

## Optimistic versioning

Every row carries a `version: Long`. Every `UPDATE` from the scheduler increments it and includes `AND version = ?` in the predicate, so two writers can't silently clobber each other. If a row's version moved out from under a scheduler — typically because the dead-execution loop revived a row whose heartbeat had gone stale — the original scheduler's `reschedule` / `markFailure` / `remove` returns 0 affected rows and is logged as a version mismatch. The revived task continues from the second scheduler's perspective, and the "lost" original run was assumed dead anyway.

You don't usually have to think about this. It's how the scheduler stays consistent across crashes, network partitions, and process restarts without you instrumenting anything.

## Scheduler name

Each scheduler instance writes its identity into `picked_by` when it leases a row. The default is the JVM hostname (`InetAddress.getLocalHost.getHostName`); override via `scheduler.scheduler-name` in config when running multiple schedulers in containers that share a hostname (e.g. multiple replicas in Kubernetes — set it to the pod name). Useful for the admin UI when you want to know which instance is running a given row.

## Trace link

`trace_parent` stores the W3C `traceparent` of the span that scheduled the row, when there was one. The execution span links to it rather than continuing it, so a task shows up as its own trace with a pointer back to the request. Re-scheduling an unpicked instance replaces the value; retries and recurring runs keep it. See the observability guide for the span layout.

## Updating the payload

A task's success path can return a value of type `Unit | A | Schedule.NextAt[A]`. Returning `Unit` keeps the existing payload; returning `A` updates the payload for the next scheduled run; returning `Schedule.NextAt(at, payload)` (custom tasks only) sets both the next run time and the payload. This is how a recurring task can carry forward state across runs — e.g. a "process new orders since X" task that updates X each run.

```scala
Task.recurring("sync-orders", Schedule.RecurringWithFixedDelay(5.minutes), payload = Instant.EPOCH) { task =>
  for {
    now    <- Clock[IO].realTimeInstant
    _      <- syncOrdersBetween(task.payload, now)
  } yield now    // returned A — becomes the new payload for next run
}
```

## Configuration

```hocon
scheduler {
  concurrency             = 10        # max parallel running tasks per scheduler instance
  polling-interval        = 10s       # how often to look for new work when idle
  heartbeat-interval      = 5m        # how often a running task pings the row
  missed-heartbeat-limit  = 6         # how many missed heartbeats before a row is considered dead
  retry-base-delay        = 30s       # first retry delay after failure
  retry-backoff-rate      = 1.5       # multiplier per attempt
  retry-max-delay         = 1h        # cap on retry delay
  max-retries             = ${?…}     # optional: drop the task after N consecutive failures
  overdue-after           = 5m        # a row due longer than this is Overdue in /admin/jobs.json; Inf turns it off
  delete-unresolved-after = 14d       # a row due longer than this is deleted if its task isn't registered
}
```

Defaults are for a "modest backend"; a high-throughput app raises `concurrency` and may want a tighter `polling-interval`. A scheduler that hosts a lot of long-running tasks raises `heartbeat-interval` so the heartbeats themselves don't dominate the load.

## Per-task retry caps and abandon hooks

`max-retries` in config is the global default. `OneTimeTask` and `CustomTask` can override it per task type and attach a dead-letter hook:

```scala
OneTimeTask[UUID](
  descriptor = TaskDescriptor[UUID]("outbox-deliver:auction"),
  execution = task => deliver(task),
  maxRetries = Some(10),
  onAbandon = Some(task => markFailed(task.payload))    // Task[A] => DBInTransaction[Unit]
)
```

When retries are exhausted, the scheduler removes the row and runs `onAbandon` **in one transaction** — the version-checked remove and the hook's writes commit atomically, so a task is never dropped without its dead-letter bookkeeping (and never bookkept without being dropped). If the abandon transaction itself fails, the row stays and the drop is retried after the next revival. Both fields are resolved from the registered task definition, never persisted — a deploy that changes them affects already-enqueued rows too. The outbox delivery tasks ([outbox.md](outbox.md)) are the worked example.

## Wiring tasks into a module

The scheduler reads task lists from the application's task providers (`recurringTasks`, `oneTimeTasks`, `customTasks`). A module contributes via `super.<thing> :+ myTask`:

```scala
trait MyModule extends RecurringTaskProvider with OneTimeTaskProvider {
  // …
  override abstract def recurringTasks: List[Task[?]] = super.recurringTasks :+ closeExpiredTask
  override abstract def oneTimeTasks: List[OneTimeTask[?]] = super.oneTimeTasks :+ analyzeImageTask
}
```

`Main` calls `scheduler.run(recurringTasks = …, oneTimeTasks = …, customTasks = …)` once at startup, passing the gathered lists. Each recurring task is `INSERT … ON CONFLICT (task_name, task_instance) DO UPDATE SET priority = EXCLUDED.priority WHERE picked = false`-ed — first startup creates the row, subsequent startups update only the priority of unrunning copies (running rows are left alone, so an in-flight run isn't disturbed). One-time and custom tasks aren't pre-registered — they're inserted whenever a service calls `schedulerClient.schedule(...)` for a specific instance.

## Failure modes the scheduler handles for you

- **Process crash mid-task.** Heartbeats stop. After `missed-heartbeat-limit` heartbeat intervals, another scheduler revives the row. The task runs again from scratch — the assumption is that tasks are idempotent, so retry-from-scratch is the recovery model.
- **Transient task failure.** Caught, logged as a WARN, scheduled for retry with backoff. After the task's `maxRetries` (falling back to the global `max-retries`, if configured), the row is removed, its `onAbandon` hook runs in the same transaction and an ERROR is logged; without a cap, retries continue indefinitely.
- **Multiple scheduler instances.** `SELECT … FOR UPDATE SKIP LOCKED` ensures only one instance picks any given row. Heartbeat `(scheduler_name, ...)` lets the dead-execution loop tell "alive elsewhere" from "actually dead".
- **A row whose task isn't registered here.** An instance picks only rows of tasks it knows. The others wait for an instance that has the task, such as the new version during a rolling deploy, or this one once a task left out by mistake is wired in. The scheduler logs a warning the first time it sees each such task name due, and the report lists the rows as orphaned. Once a row has been due for longer than `delete-unresolved-after` (`SCHEDULER_DELETE_UNRESOLVED_AFTER`), it is deleted with an error log.
- **A payload that can't be read.** It counts as a failed run: the row keeps its payload and is retried with backoff, so it runs once a version that can read it is deployed. No retry cap removes it while it can't be read, since `onAbandon` needs the payload. The failures still count, though: once the payload can be read, a task already at its cap is abandoned at its first real failure.

## Failure modes you have to handle yourself

- **Non-idempotent tasks.** A task that gets retried after a crash mid-run will run twice. Make tasks idempotent. The image variant generator uses `INSERT … ON CONFLICT DO NOTHING` so re-runs don't violate constraints; analyzers check `analyzedAt.isEmpty` first.
- **Payload schema evolution.** Once a task is enqueued, its payload sits in the table as JSON until it's picked up. If you change the payload's schema before old rows drain, they fail and retry until a version that can read them runs. Keep the decoder backwards-compatible (a new field as an `Option`, or a hand-written decoder), or rewrite the rows in a migration. That includes recurring tasks: a restart keeps the payload in the row and never replaces it with the one in the code.
- **A next run that can't be saved.** When a recurring task succeeds, or a custom one returns `NextAt`, its payload is written back to the row together with the next run. If that fails, the scheduler logs `Failed to complete … after success` and the row stays picked until it is revived like a crashed one, so the task runs again after `missed-heartbeat-limit` heartbeat intervals (30 minutes by default) and not on its schedule. A database error passes, but a payload encoder that throws fails the same way after every run. These runs still count as successes in `scheduler.executions`, so watch for the log line, which is an ERROR unless the database only couldn't be reached.
- **Removing or renaming a task.** Its rows stay until `delete-unresolved-after`, and the report is `Unhealthy` while any of them is overdue. Delete them yourself once no running version schedules the task.

## The admin UI

The scheduler report (Basic-Auth gated, GET-only) is served as an HTML page for people at `/admin/jobs.html` and as JSON for monitors at `/admin/jobs.json`. Both are rendered from the same `JobsReport`, so they always show the same values:

```bash
curl -u admin:$ADMIN_PASSWORD https://api.example.com/admin/jobs.json
```

The report has:

- An overall `status`: `Healthy`, or `Unhealthy` when any recurring task isn't `Healthy`, any row is overdue, or a running row has stalled. A failing one-time or custom row is listed but leaves `status` alone: it retries on its own, and one that fails for good (a mail to a dead address) would otherwise keep the report unhealthy until someone deletes the row. Set `maxRetries` on the `OneTimeTask` or `CustomTask` to have such rows dropped (the global `scheduler.max-retries` also caps recurring tasks, which then show `Missing` until the next start), and alert on `failingTotal` if you want to hear about a spike.
- Recurring tasks with their schedule, `health`, next run, last success/failure, consecutive failures and which instance owns the row.
- Currently running rows with their picker and last heartbeat.
- Failing rows (one or more consecutive failures), most recent first, up to 50, with the total.
- Overdue rows, oldest first, up to 50, with the total.
- Orphaned rows whose `task_name` isn't registered in the running app.
- All registered task types (recurring / one-time / custom).

Each row's `health` is one of:

| Health | Meaning |
| --- | --- |
| `Healthy` | On schedule. |
| `Failing` | The last run failed and the row retries (`consecutiveFailures` > 0). |
| `Overdue` | Not picked, and due longer ago than `scheduler.overdue-after` (`SCHEDULER_OVERDUE_AFTER`, default `5m`; `Inf` turns it off). Nothing is picking rows up: no scheduler is running, all its slots are busy, or the task isn't registered on any running instance. Keep it well above `polling-interval`, since an idle scheduler takes up to one interval to notice a due row. Takes precedence over `Failing`, since a retry nobody picks up points at the scheduler, not the task. |
| `Stalled` | Picked, but no heartbeat for `heartbeat-interval` × `missed-heartbeat-limit`. The instance running it died; another scheduler revives such rows, and with none running it stays here. |
| `Missing` | A registered recurring task with no row at all. Rows are written when a scheduler starts, so either none has started with this task, or the scheduler deleted the row: after the last retry failed (when `scheduler.max-retries` is set in config), or when the schedule has no next run. It comes back at the next start. |

The HTTP status is 200 whatever the verdict, since the report itself succeeded; a monitor alerts on `status`. Read-only — no buttons to trigger, retry, or delete; you'd add those routes yourself if you need them. It shares the `/admin` Basic-Auth subtree with the other admin routes (config, loggers, thread and heap dumps, feature flags); gate it with a strong `ADMIN_PASSWORD`.

## Testing

`Scheduler(transactor, SchedulerConfig())` against the test transactor gives you a real scheduler client without running the loop. Service specs use `transactor.inSession(scheduler.client.schedule(...))` to verify their wiring; they don't usually exercise the full execution loop, since the polling intervals make tests slow.

For end-to-end task execution in tests, call `task.execution(task)` directly on a constructed `Task[A]` (see `AuctionImageServiceSpec` for the pattern). This bypasses the scheduler entirely and runs the task body in-process, which is what you typically want — you're testing what the task does, not the scheduler itself.

## Where to look next

- [database.md](database.md) — the `DB` / `DBInTransaction` distinction shows up in `schedule` / `scheduleTransactionally`.
- [error-handling.md](error-handling.md) — how to make tasks idempotent and what to log on transient failures.
- [observability.md](observability.md) — every task execution is wrapped in an OpenTelemetry span with `task.name`, `task.instance` and `task.payload`; the descriptor's `maskedFields` keep private fields off it.
