package madrileno.utils.task

import cats.effect.std.{Semaphore, Supervisor}
import cats.effect.{Clock, IO, Resource}
import cats.syntax.all.*
import madrileno.utils.db.transactor.{DB, DatabaseUnavailable, Transactor}
import madrileno.utils.observability.{LoggingSupport, OutageLog, TelemetryContext}
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.metrics.{Counter, Meter, UpDownCounter}
import org.typelevel.otel4s.trace.StatusCode

import java.net.InetAddress
import java.time.Instant

class Scheduler(transactor: Transactor, config: SchedulerConfig = SchedulerConfig())(using Clock[IO], TelemetryContext) extends LoggingSupport {

  val client: SchedulerClient = new SchedulerClient(new ClientSchedulerRepository(), transactor, config)

  private val concurrency           = config.concurrency
  private val pollingInterval       = config.pollingInterval
  private val heartbeatInterval     = config.heartbeatInterval
  private val missedHeartbeatLimit  = config.missedHeartbeatLimit
  private val retryBaseDelay        = config.retryBaseDelay
  private val retryBackoffRate      = config.retryBackoffRate
  private val retryMaxDelay         = config.retryMaxDelay
  private val maxRetries            = config.maxRetries
  private val deleteUnresolvedAfter = config.deleteUnresolvedAfter

  private val schedulerNameToUse: IO[String] = config.schedulerName match {
    case Some(name) => IO.pure(name)
    case None       =>
      IO.blocking {
        InetAddress.getLocalHost.getHostName
      }.recover { case _ =>
        "unknown-host"
      }
  }

  def run(
    recurringTasks: List[Task[?]] = Nil,
    oneTimeTasks: List[OneTimeTask[?]] = Nil,
    customTasks: List[CustomTask[?]] = Nil
  ): Resource[IO, Unit] = {
    (for {
      schedulerName <- Resource.eval(schedulerNameToUse)
      meters        <- Resource.eval(SchedulerMeters.create(summon[TelemetryContext].meter))
      repository    <- Resource.eval(setup(schedulerName, recurringTasks, oneTimeTasks, customTasks))
      _             <- mainLoop(repository, meters)
    } yield ()).onFinalize {
      logger.info("Shutting down scheduler...")
    }
  }

  private def setup(
    schedulerName: String,
    startTasks: List[Task[?]],
    oneTimeTasks: List[OneTimeTask[?]],
    customTasks: List[CustomTask[?]]
  ): IO[SchedulerRepository] = {
    val repository = new SchedulerRepository(schedulerName, startTasks, oneTimeTasks, customTasks, summon[TelemetryContext].masking)
    logger.info(
      s"Starting scheduler with concurrency=$concurrency, pollingInterval=$pollingInterval, heartbeatInterval=$heartbeatInterval, missedHeartbeatLimit=$missedHeartbeatLimit, " +
        s"retryBaseDelay=$retryBaseDelay, retryBackoffRate=$retryBackoffRate, retryMaxDelay=$retryMaxDelay, maxRetries=$maxRetries, deleteUnresolvedAfter=$deleteUnresolvedAfter, " +
        s"initial tasks=${startTasks.map(_.taskId)}, " +
        s"registered one time tasks=${oneTimeTasks.map(_.descriptor.taskName)}, registered custom tasks=${customTasks.map(_.descriptor.taskName)}"
    ) *>
      transactor
        .inSession {
          startTasks.traverse(repository.registerOnStartup)
        }
        .as(repository)
  }

  private def reservePermits(sem: Semaphore[IO], max: Int): IO[Int] = {
    0.tailRecM { acquired =>
      if (acquired >= max)
        IO.pure(Right(acquired))
      else
        sem.tryAcquire.map {
          case true  => Left(acquired + 1)
          case false => Right(acquired)
        }
    }
  }

  private def heartbeatLoop(repository: SchedulerRepository, task: Task[?]): IO[Unit] = {
    def oneBeat: IO[Unit] =
      transactor
        .inSession {
          repository.updateHeartbeat(task)
        }
        .handleErrorWith { e =>
          logger.warn(e)(s"Heartbeat failed for ${task.taskId}")
        }

    (IO.sleep(heartbeatInterval) *> oneBeat).foreverM
  }

  private def withVersionCheck(taskId: String, operation: String)(db: DB[Boolean]): IO[Unit] =
    transactor.inSession(db).flatMap {
      case true  => IO.unit
      case false => logger.warn(s"$taskId: $operation affected 0 rows (version mismatch, likely recovered by dead execution handler)")
    }

  private def extractPayload[A](result: Unit | A | Schedule.NextAt[A]): Option[A] = result match {
    case ()                                    => None
    case nextAt: Schedule.NextAt[A @unchecked] => Some(nextAt.payload)
    case payload: A @unchecked                 => Some(payload)
  }

  private def onSuccess[A](
    repository: SchedulerRepository,
    task: Task[A],
    result: Unit | A | Schedule.NextAt[A],
    meters: SchedulerMeters
  ): IO[Unit] = {
    val taskId = task.taskId

    meters.executions.inc(Attribute("task.name", task.descriptor.taskName), Attribute("outcome", "success")) *> Clock[IO].realTimeInstant.flatMap {
      now =>
        task.schedule match {
          case _: Once =>
            logger.info(s"$taskId completed, removing") *>
              withVersionCheck(taskId, "remove")(repository.remove(task))
          case Schedule.RecurringWithFixedRate(every, _) =>
            val anchor    = task.scheduledAt.getOrElse(now)
            val candidate = anchor.plusMillis(every.toMillis)
            val next      = if (candidate.isBefore(now)) now.plusMillis(every.toMillis) else candidate
            logger.info(s"$taskId completed, next at $next") *>
              withVersionCheck(taskId, "reschedule")(repository.reschedule(task, next, extractPayload(result)))
          case Schedule.RecurringWithFixedDelay(after, _) =>
            val next = now.plusMillis(after.toMillis)
            logger.info(s"$taskId completed, next at $next") *>
              withVersionCheck(taskId, "reschedule")(repository.reschedule(task, next, extractPayload(result)))
          case Schedule.Cron(expression) =>
            expression.nextFrom(now) match {
              case Some(next) =>
                logger.info(s"$taskId completed, next at $next") *>
                  withVersionCheck(taskId, "reschedule")(repository.reschedule(task, next, extractPayload(result)))
              case None =>
                logger.error(s"$taskId: cron expression '$expression' failed to parse or has no future match, removing") *>
                  withVersionCheck(taskId, "remove")(repository.remove(task))
            }
          case Schedule.NextAt(_, _) =>
            result match {
              case nextAt: Schedule.NextAt[A @unchecked] =>
                logger.info(s"$taskId completed, next at ${nextAt.at}") *>
                  withVersionCheck(taskId, "reschedule")(repository.reschedule(task, nextAt.at, Some(nextAt.payload)))
              case _ =>
                logger.info(s"$taskId completed (custom, no continuation), removing") *>
                  withVersionCheck(taskId, "remove")(repository.remove(task))
            }
        }
    }
  }

  private def onFailure[A](
    repository: SchedulerRepository,
    task: Task[A],
    error: Throwable,
    meters: SchedulerMeters
  ): IO[Unit] = {
    val taskId     = task.taskId
    val previous   = task.consecutiveFailures.getOrElse(0)
    val failures   = previous + 1
    val shouldDrop = task.maxRetries.orElse(maxRetries).exists(failures > _)
    val outcome    = if (shouldDrop) "retries_exhausted" else "failure"

    meters.executions.inc(Attribute("task.name", task.descriptor.taskName), Attribute("outcome", outcome)) *> {
      if (shouldDrop) {
        logger.error(error)(s"$taskId exceeded max retries ($failures), abandoning") *>
          transactor
            .inTransaction {
              repository.remove(task).flatMap {
                case true  => task.onAbandon.fold(IO.unit)(_(task))
                case false =>
                  logger.warn(s"$taskId: remove affected 0 rows (version mismatch, likely recovered by dead execution handler); skipping onAbandon")
              }
            }
            .handleErrorWith(e => logger.warn(e)(s"$taskId: abandon failed, leaving task in place for retry"))
      } else {
        Clock[IO].realTimeInstant.flatMap { now =>
          val backoffMs = math.min((retryBaseDelay.toMillis * math.pow(retryBackoffRate, previous.toDouble)).toLong, retryMaxDelay.toMillis)
          val retryAt   = now.plusMillis(backoffMs)
          logger.warn(error)(s"$taskId failed (attempt $failures), retrying at $retryAt") *>
            withVersionCheck(taskId, "markFailure")(repository.markFailure(task, retryAt, failures))
        }
      }
    }
  }

  private def executeAndComplete[A](
    repository: SchedulerRepository,
    task: Task[A],
    meters: SchedulerMeters
  ): IO[Unit] = {
    val taskId   = task.taskId
    val nameAttr = Attribute("task.name", task.descriptor.taskName)
    val payload  = Either
      .catchNonFatal(task.descriptor.encoder(task.payload))
      .fold(
        thrown => s"<encoder threw ${thrown.getClass.getName}>",
        encoded => summon[TelemetryContext].masking.payload(encoded, task.descriptor.maskedFields)
      )
    val attributes = Seq(
      nameAttr,
      Attribute("task.instance", task.taskInstance),
      Attribute("task.version", task.version),
      Attribute("task.priority", task.priority.toLong),
      Attribute("task.payload", payload)
    ) ++ task.consecutiveFailures.map(f => Attribute("task.consecutive_failures", f.toLong))

    val heartbeat = Resource.make(heartbeatLoop(repository, task).start)(_.cancel)

    val builder = summon[TelemetryContext].tracer
      .spanBuilder(s"scheduler.execute ${task.descriptor.taskName}")
      .addAttributes(attributes)
    val scheduledBy = task.traceParent.flatMap(TraceParent.parse)

    val traced = scheduledBy
      .fold(builder)(context => builder.addLink(context))
      .build
      .use { span =>
        heartbeat.surround {
          IO.defer(task.execution(task)).attempt.flatMap {
            case Right(result) =>
              onSuccess(repository, task, result, meters)
                .handleErrorWith { e =>
                  logger.warn(e)(s"Failed to complete $taskId after success, it will run again")
                }
            case Left(e) =>
              span.recordException(e) *>
                span.setStatus(StatusCode.Error, e.getMessage) *>
                onFailure(repository, task, e, meters)
                  .handleErrorWith { completionError =>
                    logger.warn(completionError)(s"Failed to record failure for $taskId, it will run again")
                  }
          }
        }
      }

    Resource
      .make(meters.inFlight.inc(nameAttr))(_ => meters.inFlight.dec(nameAttr))
      .surround(traced)
  }

  private def runTaskUsingReservedPermit(
    repository: SchedulerRepository,
    task: Task[?],
    sem: Semaphore[IO],
    meters: SchedulerMeters
  ): IO[Unit] = {
    executeAndComplete(repository, task, meters).guarantee(sem.release)
  }

  private def sweepLoop(repository: SchedulerRepository, meters: SchedulerMeters) = {
    val deadThresholdMillis = heartbeatInterval.toMillis * missedHeartbeatLimit
    val detectionInterval   = heartbeatInterval * 2

    def reportRevived(revived: Int, staleThreshold: Instant): IO[Unit] =
      IO.whenA(revived > 0) {
        meters.revived.add(revived.toLong) *>
          logger.warn(s"Revived $revived dead execution(s) with heartbeat older than $staleThreshold")
      }

    def reportDeleted(deleted: List[String]): IO[Unit] =
      IO.whenA(deleted.nonEmpty) {
        val counts = deleted.groupBy(identity).map { case (name, rows) => s"$name (${rows.size})" }.toList.sorted
        meters.unresolvedDeleted.add(deleted.size.toLong) *>
          logger.error(s"Deleted rows due longer than $deleteUnresolvedAfter whose task isn't registered here: ${counts.mkString(", ")}")
      }

    def reportUnresolved(names: List[String]): IO[Unit] =
      IO.whenA(names.nonEmpty) {
        logger.warn(
          s"Due rows whose task isn't registered here: ${names.sorted.mkString(", ")}. " +
            s"They wait for an instance that has the task and are deleted once due longer than $deleteUnresolvedAfter"
        )
      }

    def sweep(alreadyReported: Set[String]): IO[Set[String]] =
      summon[TelemetryContext].tracer.span("scheduler.sweep").use { span =>
        for {
          now <- Clock[IO].realTimeInstant
          staleThreshold = now.minusMillis(deadThresholdMillis)
          swept <- transactor.inSession {
                     (
                       repository.reviveStaleExecutions(staleThreshold),
                       repository.deleteUnresolved(now.minusMillis(deleteUnresolvedAfter.toMillis)),
                       repository.unresolvedTaskNames(now)
                     ).tupled
                   }
          (revived, deleted, unresolved) = swept
          _ <- span.addAttributes(Attribute("scheduler.revived", revived.toLong), Attribute("scheduler.unresolved_deleted", deleted.size.toLong))
          _ <- reportRevived(revived, staleThreshold)
          _ <- reportDeleted(deleted)
          _ <- reportUnresolved(unresolved.filterNot(alreadyReported))
        } yield alreadyReported ++ unresolved
      }

    Set
      .empty[String]
      .iterateForeverM { alreadyReported =>
        sweep(alreadyReported)
          .handleErrorWith(e => logger.warn(e)("Error during the scheduler sweep").as(alreadyReported)) <* IO.sleep(detectionInterval)
      }
      .background
  }

  private def mainLoop(repository: SchedulerRepository, meters: SchedulerMeters): Resource[IO, Unit] =
    for {
      sem <- Resource.eval(Semaphore[IO](concurrency.toLong))
      sup <- Supervisor[IO]
      _   <- sweepLoop(repository, meters)
      _   <- pollLoop(repository, sem, sup, meters)
    } yield ()

  private def pollLoop(
    repository: SchedulerRepository,
    sem: Semaphore[IO],
    sup: Supervisor[IO],
    meters: SchedulerMeters
  ) = {
    val outage = new OutageLog
    (for {
      reserved <- reservePermits(sem, concurrency)
      _        <- if (reserved == 0) {
             sem.permit.surround(IO.unit)
           } else {
             summon[TelemetryContext].tracer
               .noopScope(transactor.inSession(repository.pickAndMark(reserved)))
               .flatTap(_ => outage.recovered(logger.info("The scheduler is picking tasks again")))
               .recoverWith { case t =>
                 val message = s"Error while picking tasks, trying again every $pollingInterval"
                 outage
                   .failed(t)(t match {
                     case DatabaseUnavailable() => logger.warn(t)(message)
                     case _                     => logger.error(t)(message)
                   })
                   .as(Nil)
               }
               .flatMap { tasks =>
                 val used   = tasks.size
                 val unused = reserved - used

                 val startWorkers =
                   tasks.traverse_ { task =>
                     sup.supervise(runTaskUsingReservedPermit(repository, task, sem, meters)).void
                   }

                 val releaseSurplus =
                   if (unused > 0) sem.releaseN(unused.toLong) else IO.unit

                 val sleepIfIdle =
                   if (used >= reserved) IO.unit else IO.sleep(pollingInterval)

                 startWorkers *> releaseSurplus *> sleepIfIdle
               }
           }
    } yield ()).foreverM.background
  }
}

private final case class SchedulerMeters(
  executions: Counter[IO, Long],
  inFlight: UpDownCounter[IO, Long],
  revived: Counter[IO, Long],
  unresolvedDeleted: Counter[IO, Long])

private object SchedulerMeters {
  def create(meter: Meter[IO]): IO[SchedulerMeters] =
    for {
      executions        <- meter.counter[Long]("scheduler.executions").create
      inFlight          <- meter.upDownCounter[Long]("scheduler.in_flight").create
      revived           <- meter.counter[Long]("scheduler.revived").create
      unresolvedDeleted <- meter.counter[Long]("scheduler.unresolved_deleted").create
    } yield SchedulerMeters(executions, inFlight, revived, unresolvedDeleted)
}
