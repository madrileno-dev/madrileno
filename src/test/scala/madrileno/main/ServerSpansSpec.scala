package madrileno.main

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import io.opentelemetry.api.common.AttributeKey
import madrileno.support.RecordingTracer
import madrileno.utils.observability.Masking
import org.http4s.headers.Referer
import org.http4s.otel4s.middleware.trace.server.ServerMiddleware
import org.http4s.{Header, HttpApp, Request, Response, Uri}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.ci.CIStringSyntax
import org.typelevel.otel4s.trace.TracerProvider

import scala.jdk.CollectionConverters.*

class ServerSpansSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  "a request span" should {
    "show the URL without secrets and addresses" in {
      val request = Request[IO](uri = Uri.unsafeFromString("/wines/42/watchers/ann%40example.com?token=s3cret&page=2"))
        .putHeaders(
          Referer(Uri.unsafeFromString("https://app.example/reset?token=s3cret")),
          Header.Raw(ci"From", "ann@example.com"),
          Header.Raw(ci"Accept-Language", "pl")
        )
      for {
        recorder <- RecordingTracer.create
        given TracerProvider[IO] = recorder.tracerProvider
        middleware <- ServerMiddleware.builder[IO](Main.spanData(Masking.default)).build
        _          <- middleware.wrapHttpApp(HttpApp.pure(Response[IO]())).run(request).flatMap(_.body.compile.drain)
        spans      <- recorder.spans
      } yield {
        val span = spans.headOption.getOrElse(fail("no span was recorded"))
        RecordingTracer.stringAttribute(span, "url.query") shouldBe Some("token=REDACTED&page=2")
        RecordingTracer.stringAttribute(span, "url.path") shouldBe Some("/wines/42/watchers/REDACTED")
        RecordingTracer.stringAttribute(span, "http.route") shouldBe Some("/wines/{id}/watchers/REDACTED")
        span.getAttributes.get(AttributeKey.stringArrayKey("http.request.header.accept-language")).asScala.toList shouldBe List("pl")
        s"${span.getName} ${span.getAttributes}" should (not include "ann" and not include "s3cret")
      }
    }
  }
}
