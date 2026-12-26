package madrileno.utils.db.transactor

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.{RecordingTracer, TestTransactor}
import madrileno.utils.observability.Masking
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

class PgTransactorTracingSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  "PgTransactor tracing" should {
    "record the statement but not the pool recycling that follows each session" in {
      for {
        recorder <- RecordingTracer.create
        spans    <- tracedTransactor(recorder.tracerProvider).use { tx =>
                   tx.inSession(summon[Session[IO]].unique(sql"SELECT 1".query(int4))).replicateA_(2) *> recorder.spans
                 }
      } yield spans.map(_.getName) shouldBe List("SELECT", "SELECT")
    }

    "record the values a statement ran with, but not redacted ones" in {
      for {
        recorder <- RecordingTracer.create
        spans    <- tracedTransactor(recorder.tracerProvider).use { tx =>
                   tx.inSession(summon[Session[IO]].unique(sql"SELECT $int4, ${text.redacted}".query(int4 ~ text))((7, "ann@example.com"))) *>
                     recorder.spans
                 }
      } yield spans.map(span => List(0, 1).map(n => RecordingTracer.stringAttribute(span, s"db.query.parameter.$n"))) shouldBe
        List(List(Some("7"), Some("?")))
    }

    "hide every value on the span and in the error of a statement that fails while it runs when contents are hidden" in {
      val strict = new Masking(showPersonalData = false, showContents = false)
      val divide = sql"SELECT $int4 / n FROM generate_series(0, 0) AS n".query(int4)
      for {
        recorder         <- RecordingTracer.create
        (outcome, spans) <- tracedTransactor(recorder.tracerProvider, strict.sqlValues).use { tx =>
                              tx.inSession(summon[Session[IO]].unique(divide)(4711)).attempt.product(recorder.spans)
                            }
      } yield {
        spans.map(RecordingTracer.stringAttribute(_, "db.query.parameter.0")) shouldBe List(Some("?"))
        val message = outcome.left.map(_.getMessage).left.getOrElse(fail("expected a division by zero"))
        message should (include("Division by zero") and not include "4711")
        spans.map(RecordingTracer.text).mkString should not include "4711"
      }
    }

    "hide a redacted value also in the error of a statement that is rejected before it runs" in {
      val nul = 0.toChar
      for {
        recorder         <- RecordingTracer.create
        (outcome, spans) <-
          tracedTransactor(recorder.tracerProvider).use { tx =>
            tx.inSession(summon[Session[IO]].unique(sql"SELECT ${text.redacted}".query(text))(s"flu$nul")).attempt.product(recorder.spans)
          }
      } yield {
        val message = outcome.left.map(_.getMessage).left.getOrElse(fail("expected an invalid text"))
        message should (include("Invalid byte sequence") and not include "flu")
        spans.map(RecordingTracer.text).mkString should not include "flu"
      }
    }
  }
}
