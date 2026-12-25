package madrileno.utils.task

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref, Resource}
import ch.qos.logback.classic.Level
import fs2.Stream
import io.opentelemetry.api.OpenTelemetry
import madrileno.support.{LogCapture, TestTransactor}
import madrileno.utils.db.transactor.{DB, DBInTransaction, NoOpenSession, Transactor}
import madrileno.utils.observability.TelemetryContext
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.data.{Identifier, Notification}

import java.net.ConnectException
import scala.concurrent.duration.*

class SchedulerLogSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private val config = SchedulerConfig(pollingInterval = 100.millis, retryBaseDelay = 100.millis)

  private final class SwitchedTransactor(
    delegate: Transactor,
    down: Ref[IO, Boolean],
    refused: Ref[IO, Int],
    error: Throwable = new ConnectException("Connection refused"))
      extends Transactor {
    override def inTransaction[A](f: DBInTransaction[A])(using NoOpenSession): IO[A] = delegate.inTransaction(f)
    override def inSession[A](f: DB[A])(using NoOpenSession): IO[A]                  =
      down.get.flatMap(if (_) refused.update(_ + 1) *> IO.raiseError(error) else delegate.inSession(f))
    override def notify(channel: Identifier, payload: String): IO[Unit]                                      = delegate.notify(channel, payload)
    override def listen(channel: Identifier, maxQueued: Int): Resource[IO, Stream[IO, Notification[String]]] = delegate.listen(channel, maxQueued)
  }

  private def waitUntil(condition: IO[Boolean]): IO[Unit] =
    condition.flatMap(if (_) IO.unit else IO.sleep(50.millis) *> waitUntil(condition)).timeout(8.seconds)

  "The scheduler" should {
    "log a failure it will retry as WARN and giving up as ERROR" in {
      val task = Task.oneTime(TaskDescriptor[Unit]("log-levels"))(_ => IO.raiseError(new RuntimeException("always fails"))).copy(maxRetries = Some(1))
      val scheduler = Scheduler(transactor, config)
      LogCapture
        .during(
          transactor.inSession(scheduler.client.schedule(task.instance("one", ()))) *>
            scheduler.run(oneTimeTasks = List(task)).surround(waitUntil(scheduler.client.listTasks.map(!_.exists(_.taskName == "log-levels"))))
        )
        .asserting { case (_, logged) =>
          logged.filter(_.getFormattedMessage.startsWith("log-levels/one")).map(_.getLevel) shouldBe List(Level.WARN, Level.ERROR)
        }
    }

    "log once when it can't pick tasks and once when it can again" in {
      for {
        down    <- Ref.of[IO, Boolean](false)
        refused <- Ref.of[IO, Int](0)
        ran     <- Ref.of[IO, Boolean](false)
        task      = Task.oneTime(TaskDescriptor[Unit]("log-outage"))(_ => ran.set(true))
        scheduler = Scheduler(new SwitchedTransactor(transactor, down, refused), config)
        captured <- LogCapture.during(scheduler.run(oneTimeTasks = List(task)).surround {
                      down.set(true) *> waitUntil(refused.get.map(_ >= 4)) *> down.set(false) *>
                        transactor.inSession(scheduler.client.schedule(task.instance("one", ()))) *> waitUntil(ran.get)
                    })
      } yield captured._2.filter(_.getFormattedMessage.contains("picking tasks")).map(_.getLevel) shouldBe List(Level.WARN, Level.INFO)
    }

    "log it as ERROR when it can't pick tasks and the database is there, since that doesn't pass by itself" in {
      for {
        down    <- Ref.of[IO, Boolean](false)
        refused <- Ref.of[IO, Int](0)
        broken    = new SwitchedTransactor(transactor, down, refused, new IllegalStateException("column does not exist"))
        scheduler = Scheduler(broken, config)
        captured <- LogCapture.during(scheduler.run().surround(down.set(true) *> waitUntil(refused.get.map(_ >= 4))))
      } yield captured._2.filter(_.getFormattedMessage.contains("picking tasks")).map(_.getLevel) shouldBe List(Level.ERROR)
    }
  }
}
