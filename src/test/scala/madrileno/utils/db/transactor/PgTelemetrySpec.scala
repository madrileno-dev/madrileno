package madrileno.utils.db.transactor

import org.scalatest.OptionValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import skunk.telemetry.{QueryCaptureConfig, TelemetryConfig}

class PgTelemetrySpec extends AnyWordSpec with Matchers with OptionValues {

  "PgTelemetry.config" should {
    "disable protocol and pool spans" in {
      PgTelemetry.config.protocolSpans shouldBe TelemetryConfig.ProtocolSpans.Disabled
      PgTelemetry.config.poolSpans shouldBe TelemetryConfig.PoolSpans.Disabled
    }

    "keep parameterised query text" in {
      PgTelemetry.config.captureQuery.queryTextPolicy shouldBe QueryCaptureConfig.QueryTextPolicy.SemconvRecommended
    }

    "summarise queries by verb and table and pass the text through" in {
      val analysis = PgTelemetry.config.queryAnalyzer.analyze("SELECT * FROM task WHERE id = $1").value
      analysis.querySummary shouldBe Some("SELECT task")
      analysis.queryText shouldBe Some("SELECT * FROM task WHERE id = $1")
      analysis.storedProcedureName shouldBe None
    }

    "omit the text of a statement it cannot summarise, since it may carry literals" in {
      PgTelemetry.config.queryAnalyzer.analyze("""NOTIFY events, '{"email":"a@b.c"}'""") shouldBe None
    }

    "name transaction control statements" in {
      val analysis = PgTelemetry.config.queryAnalyzer.analyze("COMMIT").value
      analysis.querySummary shouldBe Some("COMMIT")
      analysis.queryText shouldBe Some("COMMIT")
    }
  }
}
