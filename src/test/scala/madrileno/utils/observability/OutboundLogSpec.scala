package madrileno.utils.observability

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.trace.data.SpanData
import madrileno.support.{LogCapture, RecordingTracer}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import sttp.client4.httpclient.fs2.HttpClientFs2Backend
import sttp.client4.logging.LoggingBackend
import sttp.client4.{Request, Response, UriContext, basicRequest}

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

class OutboundLogSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  private val debugLevel = 4
  private val infoLevel  = 3

  private final case class Exchange(
    result: Either[Throwable, Response[Either[String, String]]],
    logged: List[ILoggingEvent],
    span: SpanData,
    traceparent: Option[String]) {
    val lines: List[String] = logged.map(_.getFormattedMessage)
    val everything: String  = (logged.map(event =>
      s"${event.getFormattedMessage} ${event.getMDCPropertyMap} ${Option(event.getThrowableProxy).fold("")(ThrowableProxyUtil.asString)}"
    ) ++ List(span.getName, span.getAttributes.toString, span.getEvents.asScala.map(_.getAttributes).mkString)).mkString("\n")
  }

  private def partner(
    status: Int,
    contentType: String,
    body: String
  ): Resource[IO, (Int, IO[Option[String]])] =
    Resource
      .make(IO.blocking {
        val traceparent = new AtomicReference[Option[String]](None)
        val server      = HttpServer.create(new InetSocketAddress("localhost", 0), 0)
        server.createContext(
          "/",
          (exchange: HttpExchange) => {
            traceparent.set(Option(exchange.getRequestHeaders.getFirst("traceparent")))
            exchange.getRequestBody.readAllBytes()
            val bytes = body.getBytes(UTF_8)
            exchange.getResponseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(status, bytes.length.toLong)
            exchange.getResponseBody.write(bytes)
            exchange.close()
          }
        )
        server.start()
        (server, traceparent)
      }) { case (server, _) => IO.blocking(server.stop(0)) }
      .map { case (server, traceparent) => (server.getAddress.getPort, IO(traceparent.get)) }

  private def send(
    request: Request[Either[String, String]],
    level: Int,
    traceparent: IO[Option[String]] = IO.none
  ): IO[Exchange] =
    HttpClientFs2Backend.resource[IO]().use { http =>
      RecordingTracer.create.flatMap { recorder =>
        given TelemetryContext = recorder.context
        val client             =
          OpenTelemetryTracingBackend(LoggingBackend(http, new OutboundLog(level), includeTimings = true, logResponseBody = true))
        for {
          (result, logged) <- LogCapture.during(client.send(request).attempt)
          spans            <- recorder.spans
          seen             <- traceparent
        } yield Exchange(
          result,
          logged.filter(_.getLoggerName == classOf[OutboundLog].getName),
          spans.headOption.getOrElse(fail("no span was recorded")),
          seen
        )
      }
    }

  private def order(port: Int): Request[Either[String, String]] =
    basicRequest
      .post(uri"http://localhost:$port/orders?key=api-key-1&page=2")
      .header("x-algolia-api-key", "api-key-2")
      .header("x-tenant", "t1")
      .body("""{"email":"ann@example.com","amount":12}""")
      .contentType("application/json")

  "an outbound call" should {
    "be logged at the configured level with both bodies, whatever the answer" in {
      List(200, 404, 500)
        .traverse(status =>
          partner(status, "application/json", s"""{"email":"bob@example.com","orderId":"o-$status"}""").use { case (port, _) =>
            send(order(port), infoLevel)
          }
        )
        .asserting { exchanges =>
          exchanges.map(_.logged.map(_.getLevel)) shouldBe List.fill(3)(List(Level.INFO, Level.INFO))
          exchanges.map(_.lines.last).zip(List(200, 404, 500)).foreach { case (line, status) =>
            line should (include(status.toString) and include(s"o-$status") and include("POST http://localhost"))
          }
          exchanges.foreach(_.lines.headOption.getOrElse("") should (include("\"amount\":12") and include("x-tenant: t1") and include("page=2")))
          succeed
        }
    }

    "show no secret and no personal data in the log or on the span" in {
      partner(200, "application/json", """{"email":"bob@example.com","amount":5}""")
        .use { case (port, _) => send(order(port), debugLevel) }
        .asserting { exchange =>
          exchange.everything should (not include "api-key-1" and not include "api-key-2" and not include "ann@" and not include "bob@")
          RecordingTracer.stringAttribute(exchange.span, "url.full").getOrElse("") should endWith("/orders?key=REDACTED&page=2")
          exchange.result.map(_.body) shouldBe Right(Right("""{"email":"bob@example.com","amount":5}"""))
        }
    }

    "log an answer that is not the JSON it claims to be" in {
      partner(502, "application/json", """{"token":"s3cret""")
        .use { case (port, _) => send(order(port), debugLevel) }
        .asserting(_.lines.last should (include("502") and include("<invalid JSON, 16 chars>")))
    }

    "log an HTML error page as it is, and binary answers by size only" in {
      for {
        html  <- partner(502, "text/html", "<h1>Bad gateway</h1>").use { case (port, _) => send(order(port), debugLevel) }
        image <- partner(200, "image/png", "PNGDATA").use { case (port, _) => send(order(port), debugLevel) }
      } yield {
        html.lines.last should include("<h1>Bad gateway</h1>")
        image.lines.last should (include("<image/png>") and not include "PNGDATA")
      }
    }

    "log a refused connection once, as a warning with its cause and without the key in the URL" in {
      partner(200, "text/plain", "")
        .use { case (port, _) => IO.pure(port) }
        .flatMap(port => send(order(port), debugLevel))
        .asserting { exchange =>
          val warnings = exchange.logged.filter(_.getLevel == Level.WARN)
          warnings should have size 1
          warnings.flatMap(event => Option(event.getThrowableProxy)).map(ThrowableProxyUtil.asString).mkString should include("ConnectException")
          exchange.everything should not include "api-key-1"
          exchange.result.left.map(_.getClass.getSimpleName) shouldBe Left("ConnectException")
          exchange.result.left.toOption.map(_.getMessage).getOrElse("") should (include("key=REDACTED") and not include "api-key-1")
        }
    }

    "log nothing when request logging is off" in {
      partner(200, "text/plain", "ok").use { case (port, _) => send(order(port), level = 0) }.asserting(_.logged shouldBe empty)
    }

    "give the partner the client span as its parent" in {
      partner(200, "text/plain", "ok").use { case (port, traceparent) => send(order(port), debugLevel, traceparent) }.asserting { exchange =>
        exchange.traceparent.getOrElse("") should include(exchange.span.getSpanId)
      }
    }

    "mark the client span failed for 4xx and 5xx, and name it without the query" in {
      List(200, 404, 500)
        .traverse(status => partner(status, "text/plain", "x").use { case (port, _) => send(order(port), debugLevel).map(port -> _) })
        .asserting { exchanges =>
          exchanges.map(_._2.span.getStatus.getStatusCode) shouldBe List(StatusCode.UNSET, StatusCode.ERROR, StatusCode.ERROR)
          exchanges.map(_._2.span.getName) shouldBe exchanges.map { case (port, _) => s"HTTP Client POST http://localhost:$port" }
        }
    }
  }
}
