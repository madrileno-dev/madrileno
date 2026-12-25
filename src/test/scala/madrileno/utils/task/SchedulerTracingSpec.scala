package madrileno.utils.task

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{Clock, IO, Ref}
import cats.syntax.all.*
import io.circe.Encoder
import io.opentelemetry.sdk.trace.data.SpanData
import madrileno.support.{RecordingTracer, TestTransactor}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import skunk.*
import skunk.implicits.*

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SchedulerTracingSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private val config = SchedulerConfig(pollingInterval = 100.millis, heartbeatInterval = 100.millis, missedHeartbeatLimit = 600)

  private def awaitSpan(
    recorder: RecordingTracer,
    name: String,
    remaining: FiniteDuration = 5.seconds
  ): IO[SpanData] =
    recorder.spansNamed(name).flatMap {
      case span :: _                         => IO.pure(span)
      case Nil if remaining <= Duration.Zero => IO.raiseError(new RuntimeException(s"Timed out waiting for span $name"))
      case Nil                               => IO.sleep(50.millis) *> awaitSpan(recorder, name, remaining - 50.millis)
    }

  private def queryText(span: SpanData): String = RecordingTracer.stringAttribute(span, "db.query.text").getOrElse("")

  private def heartbeatsIn(spans: List[SpanData]): List[SpanData] =
    spans.filter(s => s.getName == "UPDATE scheduled_task" && queryText(s).contains("last_heartbeat = $1"))

  private def awaitHeartbeats(
    recorder: RecordingTracer,
    count: Int,
    remaining: FiniteDuration = 5.seconds
  ): IO[Unit] =
    recorder.spans.map(heartbeatsIn).flatMap {
      case beats if beats.sizeIs >= count  => IO.unit
      case _ if remaining <= Duration.Zero => IO.raiseError(new RuntimeException(s"Timed out waiting for $count heartbeats"))
      case _                               => IO.sleep(50.millis) *> awaitHeartbeats(recorder, count, remaining - 50.millis)
    }

  private def everythingOn(span: SpanData): String = span.getAttributes.toString + span.getEvents.toString + span.getStatus.toString

  "Scheduler tracing" should {
    "keep a payload out of the error and the span of a statement the database rejects" in {
      val task = Task.oneTime(TaskDescriptor[String]("tracing-rejected"))(_ => IO.unit)
      for {
        recorder <- RecordingTracer.create
        outcome  <- tracedTransactor(recorder.tracerProvider).use { tx =>
                     val client = Scheduler(tx, config)(using Clock[IO], recorder.context).client
                     tx.inTransaction {
                       summon[Session[IO]].execute(sql"SET TRANSACTION READ ONLY".command) *>
                         client.scheduleTransactionally(task.instance("one", "reset-token"))
                     }.attempt
                   }
        spans <- recorder.spans
      } yield {
        val message = outcome.left.map(_.getMessage).left.getOrElse(fail("expected the insert to be rejected"))
        val events  = spans.flatMap(_.getEvents.asScala).map(_.getAttributes.toString).mkString
        message should (include("read-only transaction") and include("tracing-rejected") and not include "reset-token")
        events should (include("read-only transaction") and not include "reset-token")
      }
    }

    "leave idle polls out of traces while still recording the sweep" in {
      for {
        recorder <- RecordingTracer.create
        spans    <- tracedTransactor(recorder.tracerProvider).use { tx =>
                   Scheduler(tx, config)(using Clock[IO], recorder.context).run().use { _ =>
                     awaitSpan(recorder, "scheduler.sweep") *> IO.sleep(300.millis) *> recorder.spans
                   }
                 }
      } yield {
        spans.map(_.getName) should contain("scheduler.sweep")
        spans.map(_.getName) should contain("UPDATE scheduled_task")
        spans.map(_.getName) should not contain "scheduler.pick"
      }
    }

    "name the execution span after the task and nest its heartbeats under it" in {
      val descriptor = TaskDescriptor[Unit]("test-heartbeat")
      for {
        recorder <- RecordingTracer.create
        task = Task.oneTime(descriptor)(_ => awaitHeartbeats(recorder, 2))
        result <- tracedTransactor(recorder.tracerProvider).use { tx =>
                    val scheduler = Scheduler(tx, config)(using Clock[IO], recorder.context)
                    scheduler.run(oneTimeTasks = List(task)).use { _ =>
                      for {
                        _       <- tx.inSession(scheduler.client.schedule(task.instance("beat-1", ())))
                        execute <- awaitSpan(recorder, "scheduler.execute test-heartbeat")
                        spans   <- recorder.spans
                      } yield (execute, spans)
                    }
                  }
        (execute, spans) = result
        heartbeats       = heartbeatsIn(spans)
      } yield {
        execute.getParentSpanContext.isValid shouldBe false
        RecordingTracer.stringAttribute(execute, "task.instance") shouldBe Some("beat-1")
        heartbeats.size should be >= 2
        heartbeats.map(_.getParentSpanId).distinct shouldBe List(execute.getSpanId)
      }
    }

    "link the execution span to the span that scheduled the task" in {
      val descriptor = TaskDescriptor[Unit]("test-link")
      val task       = Task.oneTime(descriptor)(_ => IO.unit)
      for {
        recorder <- RecordingTracer.create
        result   <- tracedTransactor(recorder.tracerProvider).use { tx =>
                    val scheduler = Scheduler(tx, config)(using Clock[IO], recorder.context)
                    scheduler.run(oneTimeTasks = List(task)).use { _ =>
                      for {
                        _ <- recorder.context.tracer.span("request").use(_ => tx.inSession(scheduler.client.schedule(task.instance("link-1", ()))))
                        request <- awaitSpan(recorder, "request")
                        execute <- awaitSpan(recorder, "scheduler.execute test-link")
                      } yield (request, execute)
                    }
                  }
        (request, execute) = result
        links              = execute.getLinks.asScala.toList
      } yield {
        execute.getParentSpanContext.isValid shouldBe false
        links.map(_.getSpanContext.getTraceId) shouldBe List(request.getTraceId)
        links.map(_.getSpanContext.getSpanId) shouldBe List(request.getSpanId)
      }
    }

    "sanitize the payload on the execution span unless payload capture is on, also when it can't be read" in {
      val queued   = Task.oneTime(TaskDescriptor[Map[String, Map[String, String]]]("test-sanitized"))(_ => IO.unit)
      val outdated = Task.oneTime(TaskDescriptor[Map[String, Map[String, Int]]]("test-sanitized"))(_ => IO.unit)

      def executionOf(
        registered: OneTimeTask[?],
        instance: String,
        schedulerConfig: SchedulerConfig = config
      ): IO[SpanData] =
        RecordingTracer.create.flatMap { recorder =>
          tracedTransactor(recorder.tracerProvider).use { tx =>
            val scheduler = Scheduler(tx, schedulerConfig)(using Clock[IO], recorder.context)
            tx.inSession(scheduler.client.schedule(queued.instance(instance, Map("body" -> Map("ann@example.com" -> "reset-token"))))) *>
              scheduler.run(oneTimeTasks = List(registered)).surround(awaitSpan(recorder, "scheduler.execute test-sanitized"))
          }
        }

      for {
        readable   <- executionOf(queued, "readable")
        unreadable <- executionOf(outdated, "unreadable")
        captured   <- List(queued, outdated).traverse(executionOf(_, "captured", config.copy(capturePayloads = true)))
      } yield {
        List(readable, unreadable).map(RecordingTracer.stringAttribute(_, "task.payload")) shouldBe List.fill(2)(
          Some("""{"body":{"<key 1>":"<string 11>"}}""")
        )
        captured.map(RecordingTracer.stringAttribute(_, "task.payload")) shouldBe List.fill(2)(Some("""{"body":{"ann@example.com":"reset-token"}}"""))
        unreadable.getEvents.asScala.map(_.getName) should contain("exception")
        unreadable.getStatus.getDescription should include(".body.<key>")
        everythingOn(unreadable) should (not include "reset-token" and not include "ann@example.com")
      }
    }

    "run a task whose encoder throws, and keep picking tasks after it" in {
      val queued                 = Task.oneTime(TaskDescriptor[Int]("test-throwing-encoder"))(_ => IO.unit)
      val healthy                = Task.oneTime(TaskDescriptor[Int]("test-after-throwing-encoder"))(_ => IO.unit)
      val throwing: Encoder[Int] = Encoder.instance(value => throw new IllegalStateException(s"can't write $value"))
      for {
        recorder <- RecordingTracer.create
        executed <- Ref.of[IO, List[Int]](Nil)
        task = Task.oneTime(TaskDescriptor[Int]("test-throwing-encoder")(using throwing, summon))(t => executed.update(_ :+ t.payload))
        span <- tracedTransactor(recorder.tracerProvider).use { tx =>
                  val scheduler = Scheduler(tx, config)(using Clock[IO], recorder.context)
                  tx.inSession(scheduler.client.schedule(queued.instance("one", 7))) *>
                    scheduler.run(oneTimeTasks = List(task, healthy)).surround {
                      for {
                        span <- awaitSpan(recorder, "scheduler.execute test-throwing-encoder")
                        _    <- tx.inSession(scheduler.client.schedule(healthy.instance("two", 8)))
                        _    <- awaitSpan(recorder, "scheduler.execute test-after-throwing-encoder")
                      } yield span
                    }
                }
        ran <- executed.get
      } yield {
        ran shouldBe List(7)
        RecordingTracer.stringAttribute(span, "task.payload") shouldBe Some("<encoder threw java.lang.IllegalStateException>")
        everythingOn(span) should not include "can't write"
      }
    }
  }
}
