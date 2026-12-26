package madrileno.utils.events.outbox

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import madrileno.utils.db.transactor.{DBInTransaction, Transactor}
import madrileno.utils.observability.{LoggingSupport, Masking, TelemetryContext}
import madrileno.utils.task.{OneTimeTask, Task, TaskDescriptor}
import org.typelevel.otel4s.Attribute
import pl.iterators.sealedmonad.syntax.*

import java.time.Instant
import java.util.UUID

class OutboxDispatcher(
  subscriptions: List[OutboxSubscription],
  outboxRepository: OutboxRepository,
  deliveryRepository: OutboxDeliveryRepository,
  transactor: Transactor,
  config: OutboxConfig
)(using TelemetryContext)
    extends LoggingSupport {

  private val stored: Masking = summon[TelemetryContext].masking.withoutPersonalData

  private val duplicated: Set[(String, String)] =
    subscriptions.groupBy(s => (s.consumer, s.eventType)).collect { case (key, ss) if ss.sizeIs > 1 => key }.toSet
  require(duplicated.isEmpty, s"duplicate outbox subscriptions (consumer, eventType): ${duplicated.mkString(", ")}")

  private val byConsumer: Map[String, List[OutboxSubscription]] = subscriptions.groupBy(_.consumer)

  val consumers: List[String] = byConsumer.keys.toList.sorted

  def eventTypesFor(consumer: String): List[String] = byConsumer.getOrElse(consumer, Nil).map(_.eventType).distinct

  def consumersFor(eventType: String): List[String] = subscriptions.filter(_.eventType == eventType).map(_.consumer).distinct

  val deliveryTasks: List[OneTimeTask[UUID]] = byConsumer.toList.sortBy(_._1).map { case (consumer, subs) =>
    OneTimeTask[UUID](
      descriptor = TaskDescriptor[UUID](OutboxDeliveryTasks.taskName(consumer)),
      execution = task => deliver(consumer, subs, DomainEventId(task.payload), task.consecutiveFailures.getOrElse(0)),
      maxRetries = config.deliveryMaxRetries,
      onAbandon = Some { task =>
        Clock[IO].realTimeInstant.flatMap { now =>
          deliveryRepository.markFailed(DomainEventId(task.payload), consumer, None, now) *>
            recordDelivery(consumer, "exhausted")
        }
      }
    )
  }

  private val taskByConsumer: Map[String, OneTimeTask[UUID]] =
    deliveryTasks.map(t => t.descriptor.taskName.stripPrefix(OutboxDeliveryTasks.TaskNamePrefix) -> t).toMap

  def instanceFor(consumer: String, eventId: DomainEventId): Task[UUID] =
    taskByConsumer(consumer).instance(OutboxDeliveryTasks.taskInstance(eventId), eventId.unwrap)

  private def deliver(
    consumer: String,
    subs: List[OutboxSubscription],
    eventId: DomainEventId,
    attempt: Int
  ): IO[Unit] =
    transactor
      .inTransaction {
        (for {
          _ <- deliveryRepository
                 .lockForDelivery(eventId, consumer)
                 .valueOrF(logger.warn(s"outbox delivery row missing for $eventId/$consumer, skipping").as(Option.empty[String]))
                 .ensure(_ == DeliveryStatus.Pending, Option.empty[String])
          now   <- Clock[IO].realTimeInstant.seal
          event <- outboxRepository
                     .loadEvent(eventId)
                     .valueOrF(deadLetter(eventId, consumer, "domain_event row missing", now))
          _   <- showOnSpan(event).seal
          sub <- IO
                   .pure(subs.find(_.eventType == event.eventType))
                   .valueOrF(deadLetter(eventId, consumer, s"no subscription for ${event.eventType}", now))
          outcome <- reactionOf(sub, event, Delivery(eventId, consumer, attempt, event.occurredAt)).flatMap {
                       case Reaction.Done          => deliveryRepository.markCompleted(eventId, consumer, now).as(Option("completed"))
                       case Reaction.Drop(reason)  => deadLetter(eventId, consumer, reason, now)
                       case Reaction.Retry(reason) => IO.raiseError(OutboxRetryRequested(reason))
                     }.seal
        } yield outcome).run
      }
      .flatMap(_.traverse_(recordDelivery(consumer, _)))
      .handleErrorWith { error =>
        Clock[IO].realTimeInstant
          .flatMap(now => transactor.inSession(deliveryRepository.recordError(eventId, consumer, stored.text(messageOf(error)), now)))
          .handleErrorWith(e => logger.warn(e)(s"failed to record delivery error for $eventId/$consumer"))
          .flatMap(_ => IO.raiseError(error))
      }

  private def reactionOf(
    subscription: OutboxSubscription,
    event: DomainEvent,
    delivery: Delivery
  ): DBInTransaction[Reaction] =
    subscription.run(event, delivery) match {
      case Right(reaction) => reaction
      case Left(error)     => IO.pure(Reaction.Drop(s"payload decode failed ${stored.failure(error)}"))
    }

  private def showOnSpan(event: DomainEvent): IO[Unit] = {
    val telemetry = summon[TelemetryContext]
    telemetry.tracer.currentSpanOrNoop.flatMap(
      _.addAttributes(Attribute("outbox.event_type", event.eventType), Attribute("outbox.payload", telemetry.masking.payload(event.payload)))
    )
  }

  private def messageOf(error: Throwable): String = Option(error.getMessage).getOrElse(error.getClass.getName)

  private def deadLetter(
    eventId: DomainEventId,
    consumer: String,
    reason: String,
    now: Instant
  ): DBInTransaction[Option[String]] =
    logger.error(s"dead-lettering outbox delivery $eventId/$consumer: $reason") *>
      deliveryRepository.markFailed(eventId, consumer, Some(reason), now).as(Some("dropped"))

  private def recordDelivery(consumer: String, outcome: String): IO[Unit] =
    summon[TelemetryContext].meter
      .counter[Long]("outbox.deliveries")
      .create
      .flatMap(_.inc(Attribute("consumer", consumer), Attribute("outcome", outcome)))
}
