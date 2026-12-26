package madrileno.utils.events.bus

import cats.effect.std.Supervisor
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.Level
import fs2.Stream
import io.opentelemetry.api.OpenTelemetry
import madrileno.support.{LogCapture, RecordingTracer, TestData, TestTransactor}
import madrileno.utils.db.transactor.{DB, DBInTransaction, NoOpenSession, Transactor}
import madrileno.utils.events.EventCodec
import madrileno.utils.observability.{LogFields, Masking, TelemetryContext}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.data.{Identifier, Notification}

import java.net.ConnectException
import scala.concurrent.duration.*

class PostgresEventBusSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private final case class Sample(id: Int, name: String) derives EventCodec
  private final case class Contact(
    id: Int,
    email: String,
    phone: String)
      derives EventCodec

  // Unique per-test channel names so concurrent test runs against the same Postgres can't cross-talk.
  private def channel(prefix: String): String = s"${prefix}_${TestData.randomUuid().toString.replace("-", "_")}"

  private val testTimeout: FiniteDuration = 10.seconds

  "EventBusRuntime.postgres" should {
    "deliver events across separate runtime instances over the same Postgres" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        val name             = channel("eventbus_crossinst_test")
        val publisherBus     = EventBusRuntime.postgres(transactor).topic[Sample](name, maxQueued = 64)
        val subscriberBus    = EventBusRuntime.postgres(transactor).topic[Sample](name, maxQueued = 64)
        subscriberBus.subscribeAwait
          .use { stream =>
            for {
              sub <- stream.take(1).compile.lastOrError.start
              _   <- publisherBus.publish(Sample(1, "hello"))
              got <- sub.joinWithNever
            } yield got shouldBe Sample(1, "hello")
          }
          .timeout(testTimeout)
      }
    }

    "show what was published on the span of the publisher, without personal data" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        val name             = channel("eventbus_span_test")
        RecordingTracer.create.flatMap { recorder =>
          tracedTransactor(recorder.tracerProvider)
            .use { traced =>
              given TelemetryContext = recorder.context
              val bus                = EventBusRuntime.postgres(traced).topic[Contact](name, maxQueued = 64)
              recorder.context.tracer.span("request").surround(bus.publish(Contact(7, "ann@example.com", "555-0100"))) *> recorder.spans
            }
            .asserting { spans =>
              val texts = spans.map(RecordingTracer.text)
              texts.filter(text => text.contains("ann@") || text.contains("555-0100")) shouldBe empty
              texts.filter(_.contains("""{"id":7,"email":"REDACTED","phone":"REDACTED"}""")) should have size 1
              spans.filter(_.getName == "NOTIFY").map(RecordingTracer.stringAttribute(_, "db.query.parameter.0")) shouldBe List(Some(name))
            }
        }
      }
    }

    "fan out a publish to multiple subscribers on a single runtime instance" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        val bus              = EventBusRuntime.postgres(transactor).topic[Sample](channel("eventbus_fanout_test"), maxQueued = 64)
        (bus.subscribeAwait, bus.subscribeAwait).tupled
          .use { case (sa, sb) =>
            for {
              a  <- sa.take(1).compile.lastOrError.start
              b  <- sb.take(1).compile.lastOrError.start
              _  <- bus.publish(Sample(42, "broadcast"))
              ra <- a.joinWithNever
              rb <- b.joinWithNever
            } yield {
              ra shouldBe Sample(42, "broadcast")
              rb shouldBe Sample(42, "broadcast")
            }
          }
          .timeout(testTimeout)
      }
    }
  }
}

class PostgresEventBusResilienceSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private final case class Sample(id: Int, name: String) derives EventCodec

  private def channel(prefix: String): String = s"${prefix}_${TestData.randomUuid().toString.replace("-", "_")}"

  private val testTimeout: FiniteDuration = 15.seconds

  private final class FlakyListenTransactor(delegate: Transactor, failures: Ref[IO, Int]) extends Transactor {
    override def inTransaction[A](f: DBInTransaction[A])(using NoOpenSession): IO[A]                         = delegate.inTransaction(f)
    override def inSession[A](f: DB[A])(using NoOpenSession): IO[A]                                          = delegate.inSession(f)
    override def notify(channel: Identifier, payload: String): IO[Unit]                                      = delegate.notify(channel, payload)
    override def listen(channel: Identifier, maxQueued: Int): Resource[IO, Stream[IO, Notification[String]]] =
      Resource.eval(failures.modify(n => (n - 1, n))).flatMap { remaining =>
        if (remaining > 0) Resource.eval(IO.raiseError(new ConnectException("Connection refused")))
        else delegate.listen(channel, maxQueued)
      }
  }

  "EventBusRuntime.postgres" should {
    "not log as the user whose request subscribed first" in {
      Supervisor[IO].use { sup =>
        LogFields.create.flatMap { fields =>
          given Supervisor[IO]   = sup
          given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop(), fields = fields)
          val name               = channel("eventbus_user_test")
          val identifier         = Identifier.fromValue(name).toOption.getOrElse(fail(s"bad channel $name"))
          val bus                = EventBusRuntime.postgres(transactor).topic[Sample](name, maxQueued = 64)
          LogCapture
            .during(fields.scope(Map("user_id" -> "u1"))(bus.subscribeAwait.use { stream =>
              stream.take(1).compile.lastOrError.start.flatMap { sub =>
                transactor.notify(identifier, "this is not json") *> bus.publish(Sample(1, "done")) *> sub.joinWithNever
              }
            }))
            .timeout(testTimeout)
            .asserting { case (_, logged) =>
              logged.filter(_.getFormattedMessage.contains(name)).map(line => Option(line.getMDCPropertyMap.get("user_id"))) shouldBe List(None)
            }
        }
      }
    }

    "skip a notification it cannot decode, say why, and keep delivering later events" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        val name             = channel("eventbus_undecodable_test")
        val identifier       = Identifier.fromValue(name).toOption.getOrElse(fail(s"bad channel $name"))
        val bus              = EventBusRuntime.postgres(transactor).topic[Sample](name, maxQueued = 64)
        LogCapture
          .during(bus.subscribeAwait.use { stream =>
            for {
              sub <- stream.take(1).compile.lastOrError.start
              _   <- transactor.notify(identifier, "this is not json")
              _   <- transactor.notify(identifier, """{"id":7,"name":["Ann"],"email":"ann@example.com"}""")
              _   <- bus.publish(Sample(3, "after-garbage"))
              got <- sub.joinWithNever
            } yield got
          })
          .timeout(testTimeout)
          .asserting { case (got, logged) =>
            got shouldBe Sample(3, "after-garbage")
            logged.map(_.getFormattedMessage).filter(_.contains(name)) shouldBe List(
              s"Failed to decode a notification on $name: invalid JSON, payload this is not json",
              s"""Failed to decode a notification on $name: at .name: Got value '["Ann"]' with wrong type, expecting string, payload {"id":7,"name":["Ann"],"email":"REDACTED"}"""
            )
          }
      }
    }

    "show no payload on the span of the publisher or in the log when contents are hidden" in {
      Supervisor[IO].use { sup =>
        RecordingTracer.create.flatMap { recorder =>
          given Supervisor[IO]   = sup
          given TelemetryContext = recorder.context.copy(masking = new Masking(showPersonalData = false, showContents = false))
          val name               = channel("eventbus_hidden_test")
          val identifier         = Identifier.fromValue(name).toOption.getOrElse(fail(s"bad channel $name"))
          val bus                = EventBusRuntime.postgres(transactor).topic[Sample](name, maxQueued = 64)
          LogCapture
            .during(bus.subscribeAwait.use { stream =>
              for {
                sub <- stream.take(1).compile.lastOrError.start
                _   <- transactor.notify(identifier, """{"id":7,"name":["Zofia"]}""")
                _   <- recorder.context.tracer.span("publisher").surround(bus.publish(Sample(3, "Zofia")))
                _   <- sub.joinWithNever
              } yield ()
            })
            .product(recorder.spans)
            .timeout(testTimeout)
            .asserting { case ((_, logged), spans) =>
              logged.map(_.getFormattedMessage).filter(_.contains(name)) shouldBe List(
                s"Failed to decode a notification on $name: at .name: wrong type, expecting string, payload <hidden, 25 chars>"
              )
              val published = spans.map(RecordingTracer.text).mkString
              published should (include("event_bus.publish") and include("<hidden>") and not include "Zofia")
            }
        }
      }
    }

    "log once when LISTEN fails and once when it works again" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        val name             = channel("eventbus_outage_test")
        for {
          failures <- Ref.of[IO, Int](3)
          bus = EventBusRuntime.postgres(new FlakyListenTransactor(transactor, failures)).topic[Sample](name, maxQueued = 64)
          captured <- LogCapture.during(bus.subscribeAwait.use(_ => IO.unit)).timeout(testTimeout)
        } yield captured._2.filter(_.getFormattedMessage.contains(name)).map(_.getLevel) shouldBe List(Level.WARN, Level.INFO)
      }
    }

    "re-establish LISTEN after the connection drops" in {
      Supervisor[IO].use { sup =>
        given Supervisor[IO] = sup
        for {
          failures <- Ref.of[IO, Int](1)
          flaky = new FlakyListenTransactor(transactor, failures)
          bus   = EventBusRuntime.postgres(flaky).topic[Sample](channel("eventbus_reconnect_test"), maxQueued = 64)
          got <- bus.subscribeAwait
                   .use { stream =>
                     for {
                       sub <- stream.take(1).compile.lastOrError.start
                       _   <- bus.publish(Sample(9, "after-reconnect"))
                       got <- sub.joinWithNever
                     } yield got
                   }
                   .timeout(testTimeout)
          attempts <- failures.get
        } yield {
          got shouldBe Sample(9, "after-reconnect")
          attempts should be < 0
        }
      }
    }
  }
}
