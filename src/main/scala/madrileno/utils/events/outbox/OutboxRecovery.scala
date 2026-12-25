package madrileno.utils.events.outbox

import cats.effect.{Clock, IO, Ref, Resource}
import cats.syntax.all.*
import madrileno.utils.db.transactor.Transactor
import madrileno.utils.observability.{LoggingSupport, TelemetryContext}
import madrileno.utils.task.SchedulerClient
import org.typelevel.otel4s.Attribute

class OutboxRecovery(
  dispatcher: OutboxDispatcher,
  deliveryRepository: OutboxDeliveryRepository,
  schedulerClient: SchedulerClient,
  transactor: Transactor,
  config: OutboxConfig
)(using TelemetryContext)
    extends LoggingSupport {

  def recoverOnce: IO[Unit] =
    summon[TelemetryContext].tracer.span("outbox.recover").use { span =>
      for {
        opened     <- missingLedgerRows
        reenqueued <- strandedPendingRows
        _          <- span.addAttributes(Attribute("outbox.opened", opened), Attribute("outbox.reenqueued", reenqueued))
        _          <- report(opened, reenqueued)
      } yield ()
    }

  def run: Resource[IO, Unit] =
    (recoverOnce.handleErrorWith(e => logger.warn(e)("outbox recovery pass failed, trying again with the next one")) *>
      IO.sleep(config.recoveryInterval)).foreverM.background.void

  private def missingLedgerRows: IO[Long] =
    dispatcher.consumers.foldMapM { consumer =>
      transactor
        .inSession(deliveryRepository.deliveriesMissingFor(consumer, dispatcher.eventTypesFor(consumer), config.recoveryBatchSize))
        .flatMap(_.foldMapM(openAndSchedule(consumer, _)))
    }

  private def openAndSchedule(consumer: String, event: DomainEvent): IO[Long] =
    Clock[IO].realTimeInstant.flatMap { now =>
      transactor.inTransaction {
        deliveryRepository.openDelivery(event.id, consumer, now).flatMap {
          case true  => schedulerClient.scheduleTransactionally(dispatcher.instanceFor(consumer, event.id)).as(1L)
          case false => IO.pure(0L)
        }
      }
    }

  private def strandedPendingRows: IO[Long] =
    transactor
      .inSession(deliveryRepository.pendingWithoutTask(OutboxDeliveryTasks.TaskNamePrefix, config.recoveryBatchSize))
      .flatMap { stranded =>
        val (registered, unregistered) = stranded.partition { case (_, consumer) => dispatcher.consumers.contains(consumer) }
        warnOnce(unregistered.map { case (_, consumer) => consumer }.toSet) *>
          registered.foldMapM { case (eventId, consumer) =>
            transactor.inSession(schedulerClient.schedule(dispatcher.instanceFor(consumer, eventId))).as(1L)
          }
      }

  private val reportedConsumers: Ref[IO, Set[String]] = Ref.unsafe(Set.empty)

  private def warnOnce(unregistered: Set[String]): IO[Unit] =
    reportedConsumers.modify(reported => (reported ++ unregistered, unregistered -- reported)).flatMap { fresh =>
      logger
        .warn(s"pending outbox deliveries for unregistered consumers ${fresh.toList.sorted.mkString(", ")}, leaving them for drain")
        .whenA(fresh.nonEmpty)
    }

  private def report(opened: Long, reenqueued: Long): IO[Unit] =
    if (opened == 0 && reenqueued == 0) IO.unit
    else
      logger.info(s"outbox recovery: opened $opened missing deliveries, re-enqueued $reenqueued stranded deliveries") *>
        summon[TelemetryContext].meter.counter[Long]("outbox.recovered").create.flatMap { counter =>
          counter.add(opened, Attribute("case", "missing_ledger")).whenA(opened > 0) *>
            counter.add(reenqueued, Attribute("case", "stranded_task")).whenA(reenqueued > 0)
        }
}
