package madrileno.utils.observability

import cats.effect.IO
import org.http4s.Headers
import org.http4s.otel4s.middleware.instances.all.*
import org.typelevel.otel4s.Attribute
import org.typelevel.otel4s.trace.StatusCode
import sttp.capabilities.{Effect, WebSockets}
import sttp.client4.wrappers.DelegateBackend
import sttp.client4.{GenericRequest, Response, WebSocketStreamBackend}

private class OpenTelemetryTracingBackend[P](delegate: WebSocketStreamBackend[IO, P])(using tc: TelemetryContext)
    extends DelegateBackend(delegate)
    with WebSocketStreamBackend[IO, P] {
  override def send[T](request: GenericRequest[T, P & WebSockets & Effect[IO]]): IO[Response[T]] = {
    val uri               = request.uri
    val origin            = s"${uri.scheme.getOrElse("http")}://${uri.host.getOrElse("")}${uri.port.fold("")(port => s":$port")}"
    val requestAttributes =
      Seq(Attribute("http.request.method", request.method.method), Attribute("url.full", tc.masking.url(uri.toString)))
    tc.tracer
      .span(s"HTTP Client ${request.method.method} $origin", requestAttributes)
      .use { span =>
        for {
          headers  <- tc.tracer.propagate(Headers.empty)
          response <- delegate
                        .send(request.headers(headers.headers.map(h => h.name.toString -> h.value).toMap))
                        .adaptError { case error => OutboundErrors.masked(error, tc.masking) }
          _ <- span.addAttribute(Attribute("http.response.status_code", response.code.code.toLong))
          _ <- IO.whenA(response.code.isClientError || response.code.isServerError)(span.setStatus(StatusCode.Error))
        } yield OutboundErrors.masked(response, tc.masking)
      }
  }
}

object OpenTelemetryTracingBackend {
  def apply[S](backend: WebSocketStreamBackend[IO, S])(using TelemetryContext): WebSocketStreamBackend[IO, S] =
    new OpenTelemetryTracingBackend[S](backend)
}
