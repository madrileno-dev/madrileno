package madrileno.utils.task

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{Clock, IO, Ref, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.classic.{Level, LoggerContext}
import ch.qos.logback.core.read.ListAppender
import io.circe.{Decoder, Encoder, Json}
import io.opentelemetry.api.OpenTelemetry
import madrileno.support.TestTransactor
import madrileno.utils.observability.TelemetryContext
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.slf4j.LoggerFactory
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.*
import skunk.implicits.*

import java.time.Instant
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class SchedulerRecoverySpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private val config =
    SchedulerConfig(
      pollingInterval = 100.millis,
      heartbeatInterval = 100.millis,
      missedHeartbeatLimit = 600,
      retryBaseDelay = 100.millis,
      maxRetries = Some(0)
    )

  private def insertRow(row: TaskRow): IO[Unit] = withSession {
    val table = TaskRowTable
    summon[Session[IO]].execute(sql"INSERT INTO ${table.n} (${table.*}) VALUES (${table.c})".command)(row).void
  }

  private def rowFor(
    taskName: String,
    instance: String,
    data: Json,
    nextExecution: Instant,
    picked: Boolean = false,
    lastHeartbeat: Option[Instant] = None
  ): TaskRow =
    TaskRow(
      taskName = taskName,
      taskInstance = instance,
      taskData = data,
      nextExecution = nextExecution,
      picked = picked,
      pickedBy = Option.when(picked)("dead-node"),
      lastSuccess = None,
      lastFailure = None,
      consecutiveFailures = None,
      lastHeartbeat = lastHeartbeat,
      version = 0L,
      priority = 0,
      traceParent = None
    )

  private def waitUntil(condition: IO[Boolean], timeout: FiniteDuration = 8.seconds): IO[Unit] = {
    def poll(remaining: FiniteDuration): IO[Unit] =
      condition.flatMap {
        case true                           => IO.unit
        case false if remaining <= 0.millis => IO.raiseError(new RuntimeException("condition not met in time"))
        case false                          => IO.sleep(50.millis) *> poll(remaining - 50.millis)
      }
    poll(timeout)
  }

  private def rowPresent(
    client: SchedulerClient,
    taskName: String,
    instance: String
  ): IO[Boolean] =
    client.listTasks.map(_.exists(r => r.taskName == taskName && r.taskInstance == instance))

  private def findRow(taskName: String, instance: String): IO[Option[TaskRow]] =
    Scheduler(transactor, config).client.listTasks.map(_.find(row => row.taskName == taskName && row.taskInstance == instance))

  private val schedulerLog: Resource[IO, ListAppender[ILoggingEvent]] =
    Resource
      .make(IO {
        LoggerFactory.getILoggerFactory match {
          case context: LoggerContext =>
            val logger   = context.getLogger(classOf[Scheduler])
            val appender = new ListAppender[ILoggingEvent]
            appender.start()
            logger.addAppender(appender)
            (logger, appender)
          case other => fail(s"expected logback, found ${other.getClass.getName}")
        }
      }) { case (logger, appender) => IO { logger.detachAppender(appender); appender.stop() } }
      .map(_._2)

  private def awaitLoggedFailures(appender: ListAppender[ILoggingEvent], taskName: String): IO[List[String]] = {
    val failures = IO(
      appender
        .synchronized(appender.list.asScala.toList)
        .filter(_.getFormattedMessage.contains(taskName))
        .flatMap(event => Option(event.getThrowableProxy).map(thrown => s"${event.getFormattedMessage}: ${ThrowableProxyUtil.asString(thrown)}"))
    )
    waitUntil(failures.map(_.nonEmpty)) *> failures
  }

  "Scheduler" should {
    "leave a due row of a task it doesn't know for an instance that does" in {
      for {
        executed <- Ref.of[IO, List[Int]](Nil)
        known = Task.oneTime(TaskDescriptor[Int]("recovery-known"))(t => executed.update(_ :+ t.payload))
        added = Task.oneTime(TaskDescriptor[Int]("recovery-added-by-a-deploy"))(t => executed.update(_ :+ t.payload))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(added.descriptor.taskName, "new", Json.fromInt(1), now.minusSeconds(60)))
        _   <- insertRow(rowFor(known.descriptor.taskName, "old", Json.fromInt(2), now))
        _   <- Scheduler(transactor, config).run(oneTimeTasks = List(known)).surround(waitUntil(executed.get.map(_.contains(2))))
        row <- findRow(added.descriptor.taskName, "new")
        _   <- Scheduler(transactor, config).run(oneTimeTasks = List(known, added)).surround(waitUntil(executed.get.map(_.contains(1))))
      } yield row.map(r => (r.picked, r.version)) shouldBe Some((false, 0L))
    }

    "run known tasks while more unknown rows than it has slots are due before them" in {
      for {
        executed <- Ref.of[IO, List[Int]](Nil)
        task = Task.oneTime(TaskDescriptor[Int]("recovery-behind-unknown"))(t => executed.update(_ :+ t.payload))
        now <- Clock[IO].realTimeInstant
        _   <- (1 to 5).toList.traverse_(n => insertRow(rowFor("recovery-crowd", n.toString, Json.obj(), now.minusSeconds(60))))
        _   <- insertRow(rowFor(task.descriptor.taskName, "one", Json.fromInt(1), now))
        _   <- Scheduler(transactor, config.copy(concurrency = 2)).run(oneTimeTasks = List(task)).surround(waitUntil(executed.get.map(_.nonEmpty)))
        waiting <- (1 to 5).toList.traverse(n => findRow("recovery-crowd", n.toString))
      } yield waiting.flatten.map(_.picked) shouldBe List.fill(5)(false)
    }

    "delete the rows of an unknown task once they are due longer than delete-unresolved-after" in {
      for {
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor("recovery-removed", "long-overdue", Json.obj(), now.minusSeconds(7200)))
        _   <- insertRow(rowFor("recovery-removed", "due", Json.obj(), now.minusSeconds(1800)))
        _ <- insertRow(rowFor("recovery-removed", "running-elsewhere", Json.obj(), now.minusSeconds(7200), picked = true, lastHeartbeat = Some(now)))
        _ <- Scheduler(transactor, config.copy(deleteUnresolvedAfter = 1.hour))
               .run()
               .surround(waitUntil(findRow("recovery-removed", "long-overdue").map(_.isEmpty)))
        kept <- List("due", "running-elsewhere").traverse(findRow("recovery-removed", _))
      } yield kept.map(_.isDefined) shouldBe List(true, true)
    }

    "never delete a row of a task it knows, however long it waits for a slot" in {
      val task = Task.oneTime(TaskDescriptor[Int]("recovery-no-slot"))(_ => IO.never)
      for {
        now <- Clock[IO].realTimeInstant
        _   <- List("a", "b").traverse_(id => insertRow(rowFor(task.descriptor.taskName, id, Json.fromInt(1), now.minusSeconds(7200))))
        _   <- insertRow(rowFor("recovery-marks-the-sweep", "one", Json.obj(), now.minusSeconds(7200)))
        _   <- Scheduler(transactor, config.copy(concurrency = 1, deleteUnresolvedAfter = 1.hour))
               .run(oneTimeTasks = List(task))
               .surround(waitUntil(findRow("recovery-marks-the-sweep", "one").map(_.isEmpty)))
        rows <- List("a", "b").traverse(findRow(task.descriptor.taskName, _))
      } yield rows.map(_.isDefined) shouldBe List(true, true)
    }

    "keep the rows of an unknown task for 14 days by default" in {
      for {
        now <- Clock[IO].realTimeInstant
        day = 24 * 3600L
        _    <- insertRow(rowFor("recovery-default", "13-days", Json.obj(), now.minusSeconds(13 * day)))
        _    <- insertRow(rowFor("recovery-default", "15-days", Json.obj(), now.minusSeconds(15 * day)))
        _    <- Scheduler(transactor, config).run().surround(waitUntil(findRow("recovery-default", "15-days").map(_.isEmpty)))
        kept <- findRow("recovery-default", "13-days")
      } yield kept shouldBe defined
    }

    "warn about each unknown task name once" in {
      def warnings(appender: ListAppender[ILoggingEvent]): IO[List[String]] =
        IO(
          appender
            .synchronized(appender.list.asScala.toList)
            .filter(_.getLevel == Level.WARN)
            .map(_.getFormattedMessage)
            .filter(_.contains("recovery-warned"))
        )
      schedulerLog.use { appender =>
        for {
          now    <- Clock[IO].realTimeInstant
          _      <- insertRow(rowFor("recovery-warned", "one", Json.obj(), now))
          _      <- insertRow(rowFor("recovery-warned", "two", Json.obj(), now))
          logged <- Scheduler(transactor, config).run().surround {
                      waitUntil(warnings(appender).map(_.nonEmpty)) *> IO.sleep(config.heartbeatInterval.toMillis.millis * 6) *> warnings(appender)
                    }
        } yield logged should have size 1
      }
    }

    "retry a row whose payload it can't read, keeping the payload, and still run the readable ones" in {
      val garbage = Json.fromString("not an int")
      for {
        executed <- Ref.of[IO, List[Int]](Nil)
        task = Task.oneTime(TaskDescriptor[Int]("recovery-unreadable"))(t => executed.update(_ :+ t.payload))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(task.descriptor.taskName, "unreadable", garbage, now))
        _   <- insertRow(rowFor(task.descriptor.taskName, "readable", Json.fromInt(7), now))
        _   <- Scheduler(transactor, config.copy(maxRetries = None)).run(oneTimeTasks = List(task)).surround {
               waitUntil(findRow(task.descriptor.taskName, "unreadable").map(_.exists(_.consecutiveFailures.exists(_ >= 2)))) *>
                 waitUntil(findRow(task.descriptor.taskName, "readable").map(_.isEmpty))
             }
        row <- findRow(task.descriptor.taskName, "unreadable")
        ran <- executed.get
      } yield {
        ran shouldBe List(7)
        row.map(_.taskData) shouldBe Some(garbage)
        row.flatMap(_.lastFailure) shouldBe defined
      }
    }

    "log where a payload can't be read, but not what it holds" in {
      val task = Task.oneTime(TaskDescriptor[Map[String, Map[String, Int]]]("recovery-secret"))(_ => IO.unit)
      schedulerLog.use { appender =>
        for {
          now <- Clock[IO].realTimeInstant
          _   <-
            insertRow(rowFor(task.descriptor.taskName, "one", Json.obj("body" -> Json.obj("ann@example.com" -> Json.fromString("reset-token"))), now))
          logged <- Scheduler(transactor, config).run(oneTimeTasks = List(task)).surround {
                      awaitLoggedFailures(appender, task.descriptor.taskName)
                    }
        } yield {
          logged.head should include("at .body.REDACTED: Int")
          logged.mkString should (not include "reset-token" and not include "ann@example.com")
        }
      }
    }

    "treat a payload whose decoder throws as one it can't read" in {
      val throwing = Decoder.decodeString.map(_.toInt)
      for {
        executed <- Ref.of[IO, List[Int]](Nil)
        task = Task.oneTime(TaskDescriptor[Int]("recovery-throwing-decoder")(using summon, throwing))(t => executed.update(_ :+ t.payload))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(task.descriptor.taskName, "unreadable", Json.fromString("not an int"), now))
        _   <- insertRow(rowFor(task.descriptor.taskName, "readable", Json.fromString("7"), now))
        _   <- Scheduler(transactor, config).run(oneTimeTasks = List(task)).surround {
               waitUntil(findRow(task.descriptor.taskName, "unreadable").map(_.exists(_.consecutiveFailures.exists(_ >= 1)))) *>
                 waitUntil(findRow(task.descriptor.taskName, "readable").map(_.isEmpty))
             }
        ran <- executed.get
      } yield ran shouldBe List(7)
    }

    "log what a decoder threw, but not the value it threw on" in {
      val throwing = Decoder.decodeString.map(_.toInt)
      val task     = Task.oneTime(TaskDescriptor[Int]("recovery-throwing-secret")(using summon, throwing))(_ => IO.unit)
      schedulerLog.use { appender =>
        for {
          now    <- Clock[IO].realTimeInstant
          _      <- insertRow(rowFor(task.descriptor.taskName, "one", Json.fromString("reset-token"), now))
          logged <- Scheduler(transactor, config).run(oneTimeTasks = List(task)).surround {
                      awaitLoggedFailures(appender, task.descriptor.taskName)
                    }
        } yield {
          logged.head should include("java.lang.NumberFormatException")
          logged.mkString should not include "reset-token"
        }
      }
    }

    "count a task that throws before it returns its IO as a failed run" in {
      val task = Task.oneTime(TaskDescriptor[Int]("recovery-throwing-task"))(_ => throw new IllegalStateException("thrown outside IO"))
      for {
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(task.descriptor.taskName, "one", Json.fromInt(7), now))
        _   <- Scheduler(transactor, config.copy(maxRetries = None)).run(oneTimeTasks = List(task)).surround {
               waitUntil(findRow(task.descriptor.taskName, "one").map(_.exists(_.consecutiveFailures.exists(_ >= 2))))
             }
      } yield succeed
    }

    "keep a row whose payload it can't read past the retry limit, since onAbandon can't run without the payload" in {
      for {
        abandoned <- Ref.of[IO, Int](0)
        task = OneTimeTask[Int](
                 TaskDescriptor[Int]("recovery-unreadable-capped"),
                 _ => IO.raiseError(new RuntimeException("always fails")),
                 maxRetries = Some(0),
                 onAbandon = Some(_ => abandoned.update(_ + 1))
               )
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(task.descriptor.taskName, "unreadable", Json.fromString("not an int"), now))
        _   <- insertRow(rowFor(task.descriptor.taskName, "readable", Json.fromInt(7), now))
        _   <- Scheduler(transactor, config).run(oneTimeTasks = List(task)).surround {
               waitUntil(findRow(task.descriptor.taskName, "unreadable").map(_.exists(_.consecutiveFailures.exists(_ >= 2)))) *>
                 waitUntil(findRow(task.descriptor.taskName, "readable").map(_.isEmpty))
             }
        count <- abandoned.get
      } yield count shouldBe 1
    }

    "run a row again once a deploy can read its payload" in {
      final case class Renamed(newName: Int)
      given Encoder[Renamed] = Encoder.forProduct1("newName")(_.newName)
      val strict             = Decoder.forProduct1("newName")(Renamed.apply)
      val tolerant           = strict.or(Decoder.forProduct1("oldName")(Renamed.apply))
      for {
        executed <- Ref.of[IO, List[Int]](Nil)
        taskReading =
          (decoder: Decoder[Renamed]) =>
            Task.oneTime(TaskDescriptor[Renamed]("recovery-renamed-field")(using summon, decoder))(t => executed.update(_ :+ t.payload.newName))
        failed = findRow("recovery-renamed-field", "queued").map(_.exists(_.consecutiveFailures.exists(_ >= 1)))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor("recovery-renamed-field", "queued", Json.obj("oldName" -> Json.fromInt(5)), now))
        _ <- Scheduler(transactor, config.copy(retryBaseDelay = 2.seconds)).run(oneTimeTasks = List(taskReading(strict))).surround(waitUntil(failed))
        _ <- Scheduler(transactor, config).run(oneTimeTasks = List(taskReading(tolerant))).surround(waitUntil(executed.get.map(_.contains(5))))
      } yield succeed
    }

    "revive an execution whose owner stopped sending heartbeats" in {
      for {
        runs <- Ref.of[IO, Int](0)
        descriptor = TaskDescriptor[Unit]("recovery-dead-execution")
        task       = Task.oneTime(descriptor)(_ => runs.update(_ + 1))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(descriptor.taskName, "stuck", Json.obj(), now, picked = true, lastHeartbeat = Some(now.minusSeconds(3600))))
        scheduler = Scheduler(transactor, config)
        client    = scheduler.client
        outcome <- scheduler.run(oneTimeTasks = List(task)).use { _ =>
                     for {
                       _    <- waitUntil(runs.get.map(_ >= 1))
                       _    <- waitUntil(rowPresent(client, descriptor.taskName, "stuck").map(!_))
                       seen <- runs.get
                     } yield seen
                   }
      } yield outcome shouldBe 1
    }

    "revive an execution that was picked but never heartbeated at all" in {
      for {
        runs <- Ref.of[IO, Int](0)
        descriptor = TaskDescriptor[Unit]("recovery-never-beat")
        task       = Task.oneTime(descriptor)(_ => runs.update(_ + 1))
        now <- Clock[IO].realTimeInstant
        _   <- insertRow(rowFor(descriptor.taskName, "silent", Json.obj(), now, picked = true, lastHeartbeat = None))
        scheduler = Scheduler(transactor, config)
        outcome <- scheduler.run(oneTimeTasks = List(task)).use(_ => waitUntil(runs.get.map(_ >= 1)) *> runs.get)
      } yield outcome shouldBe 1
    }
  }
}
