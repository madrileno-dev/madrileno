package madrileno.utils.task

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import io.opentelemetry.api.OpenTelemetry
import madrileno.support.TestTransactor
import madrileno.utils.observability.TelemetryContext
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer

class SchedulerClientSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private lazy val client = Scheduler(transactor, SchedulerConfig()).client
  private val task        = Task.oneTime(TaskDescriptor[Unit]("scheduler-client-probe"))(_ => IO.unit)

  private def scheduled: IO[List[String]] = client.listTasks.map(_.filter(_.taskName == "scheduler-client-probe").map(_.taskInstance))

  "schedule" should {
    "commit with the transaction it runs in" in {
      (transactor.inTransaction(client.schedule(task.instance("committed", ()))) *> scheduled).asserting(_ should contain("committed"))
    }

    "roll back with the transaction it runs in" in {
      val rolledBack = transactor.inTransaction {
        client.schedule(task.instance("rolled-back", ())) *> IO.raiseError[Unit](new RuntimeException("after scheduling"))
      }
      (rolledBack.attempt *> scheduled).asserting(_ should not contain "rolled-back")
    }
  }
}
