package madrileno.utils.observability

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import com.sun.net.httpserver.{HttpExchange, HttpServer}
import io.circe.parser.parse
import io.opentelemetry.api.trace.StatusCode as SpanStatus
import io.opentelemetry.sdk.trace.data.SpanData
import madrileno.support.{LogCapture, RecordingTracer}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import sttp.client4.circe.{asJson, asJsonEither}
import sttp.client4.httpclient.fs2.HttpClientFs2Backend
import sttp.client4.logging.LoggingBackend
import sttp.client4.{Request, Response, ResponseException, SttpClientException, UriContext, asStringOrFail, basicRequest}
import sttp.model.{Header, ResponseMetadata, StatusCode}

import java.io.{PrintWriter, StringWriter}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

class OutboundLogSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  private val debugLevel = 4
  private val infoLevel  = 3

  private final case class Exchange[T](
    result: Either[Throwable, Response[T]],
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

  private def send[T](
    request: Request[T],
    level: Int,
    traceparent: IO[Option[String]] = IO.none,
    masking: Masking = Masking.default
  ): IO[Exchange[T]] =
    HttpClientFs2Backend.resource[IO]().use { http =>
      RecordingTracer.create.flatMap { recorder =>
        given TelemetryContext = recorder.context.copy(masking = masking)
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

  private def logOf(write: OutboundLog => IO[Unit]): IO[String] =
    RecordingTracer.create.flatMap { recorder =>
      LogCapture.during(write(new OutboundLog(debugLevel)(using recorder.context))).map { case (_, logged) =>
        logged.filter(_.getLoggerName == classOf[OutboundLog].getName).map(_.getFormattedMessage).mkString("\n")
      }
    }

  private def stackTrace(error: Throwable): String = {
    val text = new StringWriter
    error.printStackTrace(new PrintWriter(text))
    text.toString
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

    "show neither body when contents are hidden, in the log, on the span or in the error" in {
      partner(500, "application/json", """{"diagnosis":"flu"}""")
        .use { case (port, _) =>
          send(order(port).response(asStringOrFail), debugLevel, masking = new Masking(showPersonalData = false, showContents = false))
        }
        .asserting { exchange =>
          exchange.everything should (not include "flu" and not include "\"amount\"")
          exchange.lines.headOption.getOrElse("") should (include("/orders?key=REDACTED&page=2") and include("""body="<hidden, 39 chars>""""))
          exchange.lines.last should (include("500") and include("""body="<hidden, 19 chars>""""))
          exchange.result.left.toOption.map(stackTrace).getOrElse("") should (include("statusCode: 500") and not include "flu")
        }
    }

    "log an answer that is not the JSON it claims to be" in {
      partner(502, "application/json", """{"token":"s3cret""")
        .use { case (port, _) => send(order(port), debugLevel) }
        .asserting(_.lines.last should (include("502") and include("<invalid JSON, 16 chars>")))
    }

    "mask by name in an answer that is not JSON" in {
      partner(500, "application/xml", "<r><Password>hunter2</Password><id>7</id></r>")
        .use { case (port, _) => send(order(port), debugLevel) }
        .asserting(_.lines.last should (include("<id>7</id>") and not include "hunter2"))
    }

    "log an answer the app can't use, with the reason and without its private values" in {
      val answer = ResponseMetadata(StatusCode.Ok, "OK", List(Header("Content-Type", "application/json")))
      val body   = """{"orderId":7,"token":"s3cret"}"""
      val reason = parse(body).flatMap(_.hcursor.get[String]("orderId")).left.getOrElse(fail("expected a failure"))
      List(ResponseException.DeserializationException(body, reason, answer), ResponseException.UnexpectedStatusCode(body, answer))
        .traverse(error => logOf(_.response(order(1), answer, None, None, Some(error))))
        .asserting { logged =>
          logged.foreach(_ should (include("\"orderId\":7") and not include "s3cret"))
          logged.headOption.getOrElse("") should include("at .orderId: Got value '7' with wrong type, expecting string")
        }
    }

    "leave the answer to the app when a call fails, but not in the text of the error" in {
      val body = """{"orderId":"o-1","token":"s3cret","email":"bob@example.com"}"""
      partner(500, "application/json", body)
        .use { case (port, _) => send(order(port).response(asStringOrFail), debugLevel) }
        .asserting { exchange =>
          val error = exchange.result.left.getOrElse(fail("expected a failure"))
          stackTrace(error) should (include("statusCode: 500") and include("\"orderId\":\"o-1\"") and not include "s3cret" and not include "bob@")
          stackTrace(error) should not include "api-key-1"
          exchange.everything should (include("statusCode: 500") and not include "s3cret" and not include "bob@")
          ResponseException.find(error).collect { case ResponseException.UnexpectedStatusCode(answer, _) => answer } shouldBe Some(body)
          error shouldBe a[SttpClientException.ResponseHandlingException[?]]
        }
    }

    "do the same for a failure that is returned, since the app may raise it" in {
      val body = """{"orderId":7,"token":"s3cret","email":"bob@example.com"}"""
      List(500, 200)
        .traverse(status =>
          partner(status, "application/json", body).use { case (port, _) => send(order(port).response(asJson[Map[String, String]]), debugLevel) }
        )
        .asserting { exchanges =>
          val errors = exchanges.map(_.result.flatMap(_.body).left.getOrElse(fail("expected a failure")))
          errors.foreach(stackTrace(_) should (not include "s3cret" and not include "bob@"))
          errors.map(_.getMessage) shouldBe List(
            """statusCode: 500, response: {"orderId":7,"token":"REDACTED","email":"REDACTED"}""",
            "at .orderId: Got value '7' with wrong type, expecting string"
          )
          errors.collect {
            case ResponseException.UnexpectedStatusCode(answer, _)        => answer
            case ResponseException.DeserializationException(answer, _, _) => answer
          } shouldBe List(body, body)
        }
    }

    "name the type of an answer that was decoded, since its text can't be masked by name" in {
      partner(500, "application/json", """{"token":"s3cret"}""")
        .use { case (port, _) => send(order(port).response(asJsonEither[Map[String, String], Map[String, String]]), debugLevel) }
        .asserting { exchange =>
          val error = exchange.result.flatMap(_.body).left.getOrElse(fail("expected a failure"))
          stackTrace(error) should (include("statusCode: 500, response: <") and not include "s3cret")
          ResponseException.find(error).collect { case ResponseException.UnexpectedStatusCode(answer, _) => answer } shouldBe
            Some(Map("token" -> "s3cret"))
        }
    }

    "not fail the call when it can't be logged" in {
      val answer  = ResponseMetadata(StatusCode.Ok, "OK", Nil)
      val hostile = new IllegalStateException("x") { override def toString: String = throw new IllegalArgumentException("no text") }
      logOf(_.response(order(1), answer, None, None, Some(ResponseException.DeserializationException("body", hostile, answer))))
        .asserting(_ should include("could not be logged: java.lang.IllegalArgumentException"))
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

    "log an answer in a binary format by its type only, also when http4s takes the type for text" in {
      partner(200, "application/x-protobuf", "\n\u0003Ann\u0012\f+48600100200\u0018\u0007")
        .use { case (port, _) => send(order(port), debugLevel) }
        .asserting(_.lines.last should (include("<application/x-protobuf>") and not include "Ann" and not include "+48600100200"))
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
          exchanges.map(_._2.span.getStatus.getStatusCode) shouldBe List(SpanStatus.UNSET, SpanStatus.ERROR, SpanStatus.ERROR)
          exchanges.map(_._2.span.getName) shouldBe exchanges.map { case (port, _) => s"HTTP Client POST http://localhost:$port" }
        }
    }
  }
}
