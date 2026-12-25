package madrileno.utils.observability

import cats.effect.IO
import org.http4s.MediaType
import sttp.client4.logging.{Log, ResponseTimings}
import sttp.client4.{GenericRequest, ResponseException, StringBody}
import sttp.model.{Header, HeaderNames, ResponseMetadata}

import scala.concurrent.duration.Duration

final class OutboundLog(level: Int)(using tc: TelemetryContext) extends Log[IO] with LoggingSupport {
  import OutboundLog.*

  override def beforeRequestSend(request: GenericRequest[?, ?]): IO[Unit] = safely {
    def body = request.body match {
      case StringBody(text, _, defaultType) => shownBody(request.contentType.orElse(Some(defaultType.toString)), text)
      case other                            => s" body=<${other.show}>"
    }
    val options = request.loggingOptions
    logAt(level, requestContext(request))(
      s"HTTP ${call(request)}${headers(request.headers, options.logRequestHeaders)}${if (options.logRequestBody.getOrElse(true)) body else ""}"
    )
  }

  override def response(
    request: GenericRequest[?, ?],
    response: ResponseMetadata,
    responseBody: Option[String],
    timings: Option[ResponseTimings],
    exception: Option[ResponseException[?]]
  ): IO[Unit] = safely {
    val contentType = response.header(HeaderNames.ContentType)
    def body        = exception match {
      case Some(ResponseException.DeserializationException(text, cause, _)) =>
        s"${shownBody(contentType, text)} which can't be read ${tc.masking.failure(cause)}"
      case Some(ResponseException.UnexpectedStatusCode(text: String, _)) => shownBody(contentType, text)
      case _                                                             => responseBody.fold("")(shownBody(contentType, _))
    }
    val elapsed = timings.map(timing => timing.bodyReceived.getOrElse(timing.bodyHandled))
    val context = requestContext(request) ++ elapsed.map(time => "http.duration" -> time.toNanos.toString) +
      ("http.response.status_code" -> response.code.code.toString)
    logAt(level, context)(
      s"HTTP ${response.code.code} from ${call(request)}${took(elapsed)}${headers(response.headers, request.loggingOptions.logResponseHeaders)}$body"
    )
  }

  override def requestException(
    request: GenericRequest[?, ?],
    timing: Option[Duration],
    exception: Throwable
  ): IO[Unit] = safely {
    IO.whenA(isLogged(level))(
      logger.warn(requestContext(request), OutboundErrors.masked(exception, tc.masking))(s"HTTP ${call(request)} failed${took(timing)}")
    )
  }

  private def safely(log: => IO[Unit]): IO[Unit] =
    IO.defer(log).handleErrorWith(error => logger.warn(s"An outbound call could not be logged: ${error.getClass.getName}"))

  private def call(request: GenericRequest[?, ?]): String = s"${request.method.method} ${tc.masking.url(request.uri.toString)}"

  private def requestContext(request: GenericRequest[?, ?]): Map[String, String] =
    Map("http.request.method" -> request.method.method, "http.request.uri" -> tc.masking.url(request.uri.toString))

  private def headers(headers: Seq[Header], enabled: Option[Boolean]): String = {
    def value(header: Header): String =
      if (tc.masking.hides(header.name.toLowerCase)) Masking.Mask
      else if (urlHeaders(header.name.toLowerCase)) tc.masking.url(header.value)
      else tc.masking.text(header.value)
    if (enabled.getOrElse(true)) headers.map(header => s"${header.name}: ${value(header)}").mkString(" Headers(", ", ", ")") else ""
  }

  private def shownBody(contentType: Option[String], text: String): String =
    contentType.flatMap(MediaType.parse(_).toOption) match {
      case Some(mediaType) if mediaType.binary && !textSubtypes.exists(mediaType.subType.endsWith) =>
        s" body=<${mediaType.mainType}/${mediaType.subType}>"
      case _ => s""" body="${tc.masking.body(contentType, text)}""""
    }

  private def took(duration: Option[Duration]): String = duration.fold("")(time => s" in ${time.toMillis} ms")
}

object OutboundLog {
  private val urlHeaders   = Set("location", "referer")
  private val textSubtypes = List("json", "xml", "x-www-form-urlencoded")
}
