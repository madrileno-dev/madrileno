package madrileno.support

import cats.effect.IO
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import madrileno.utils.observability.TelemetryContext
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.trace.Tracer

import scala.jdk.CollectionConverters.*

final class RecordingMeter(reader: InMemoryMetricReader, val context: TelemetryContext) {
  def counts(name: String): IO[Map[Map[String, String], Long]] = IO {
    reader.collectAllMetrics.asScala
      .filter(_.getName == name)
      .flatMap(_.getLongSumData.getPoints.asScala)
      .map(point => point.getAttributes.asMap.asScala.map { case (key, value) => key.getKey -> value.toString }.toMap -> point.getValue)
      .toMap
  }
}

object RecordingMeter {
  def create: IO[RecordingMeter] = {
    val reader = InMemoryMetricReader.create()
    val sdk    = OpenTelemetrySdk.builder().setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()
    OtelJava.fromJOpenTelemetry[IO](sdk).flatMap { otel =>
      otel.meterProvider.get("madrileno.test").map(meter => new RecordingMeter(reader, TelemetryContext(meter, Tracer.noop[IO], sdk)))
    }
  }
}
