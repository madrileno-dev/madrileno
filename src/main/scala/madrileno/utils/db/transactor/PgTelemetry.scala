package madrileno.utils.db.transactor

import skunk.telemetry.{QueryAnalyzer, QueryCaptureConfig, TelemetryConfig}

object PgTelemetry {
  val analyzer: QueryAnalyzer = QueryAnalyzer { sql =>
    QuerySummary.of(sql).map { summary =>
      QueryAnalyzer.Analysis(queryText = Some(sql), storedProcedureName = None, querySummary = Some(summary))
    }
  }

  val config: TelemetryConfig =
    TelemetryConfig.default
      .withProtocolSpans(TelemetryConfig.ProtocolSpans.Disabled)
      .withPoolSpans(TelemetryConfig.PoolSpans.Disabled)
      .withCaptureQuery(QueryCaptureConfig.recommended.withQueryParametersPolicy(QueryCaptureConfig.QueryParametersPolicy.All))
      .withQueryAnalyzer(analyzer)
}
