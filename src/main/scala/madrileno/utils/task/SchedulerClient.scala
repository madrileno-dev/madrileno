package madrileno.utils.task

import cats.effect.IO
import madrileno.utils.db.transactor.{DB, DBInTransaction, Transactor}
import madrileno.utils.observability.TelemetryContext

class SchedulerClient private[task] (
  repository: ClientSchedulerRepository,
  transactor: Transactor,
  private[task] val config: SchedulerConfig
)(using TelemetryContext) {
  def schedule[A](task: Task[A]): DB[Boolean] =
    stamped(task).flatMap(repository.save)

  def scheduleTransactionally[A](task: Task[A]): DBInTransaction[Boolean] =
    stamped(task).flatMap(repository.save)

  def scheduleIfNotExists[A](task: Task[A]): DB[Boolean] =
    stamped(task).flatMap(repository.saveIfNotExists)

  private def stamped[A](task: Task[A]): IO[Task[A]] =
    summon[TelemetryContext].tracer.currentSpanContext.map(context => task.copy(traceParent = context.filter(_.isValid).map(TraceParent.of)))

  private[task] def listTasks: IO[List[TaskRow]] =
    transactor.inSession(repository.list)
}
