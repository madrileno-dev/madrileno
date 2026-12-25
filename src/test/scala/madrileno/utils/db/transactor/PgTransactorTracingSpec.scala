package madrileno.utils.db.transactor

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.{RecordingTracer, TestTransactor}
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
  }
}
