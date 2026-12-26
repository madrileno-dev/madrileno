package madrileno.main

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref}
import madrileno.support.{LogCapture, TestApplicationLoader, TestData}
import madrileno.utils.observability.Masking
import org.http4s.headers.{Authorization, `Content-Type`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{BasicCredentials, EntityEncoder, HttpRoutes, MediaType, Method, Request, Response, Status, Uri, UrlForm}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import pl.iterators.stir.server.Directives.*
import pl.iterators.stir.server.{Directives, ToHttpRoutes}

class ContentsStayOutOfLogsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestApplicationLoader {

  override protected def testMasking: Masking = new Masking(showPersonalData = false, showContents = false)

  private lazy val routes: IO[HttpRoutes[IO]] = WebSocketBuilder2[IO].map(application.routes(_).toHttpRoutes).memoize.flatten

  private lazy val admin = Authorization(BasicCredentials(application.adminConfig.user, application.adminConfig.password))

  private def post(
    path: String,
    body: String,
    mediaType: MediaType = MediaType.application.json
  ): IO[(Response[IO], List[String])] = {
    val request = Request[IO](Method.POST, Uri.unsafeFromString(path))
      .withEntity(body)(using EntityEncoder.stringEncoder)
      .withContentType(`Content-Type`(mediaType))
      .putHeaders(admin)
    LogCapture
      .during(routes.flatMap(_.orNotFound.run(request)).flatMap(_.toStrict(None)))
      .map { case (response, logged) => (response, logged.map(_.getFormattedMessage)) }
  }

  private val marker = s"flu-${TestData.randomUuid()}"

  "the logs of a deployment that hides contents" should {
    "show the request and its outcome, but no body" in {
      post("/v1/auth/firebase?page=2", s"""{"firebaseJwtToken":"test-token","diagnosis":"$marker"}""").asserting { case (response, lines) =>
        response.status shouldBe Status.Ok
        lines.filter(_.contains(marker)) shouldBe empty
        lines.exists(line => line.contains("POST /v1/auth/firebase?page=2") && line.contains("body=<hidden>")) shouldBe true
        lines.exists(line => line.startsWith("HTTP/1.1 200") && line.contains("body=<hidden>")) shouldBe true
      }
    }

    "not quote a value of a body that is refused" in {
      val toggle = "/admin/feature-flags/checkout/toggle"
      for {
        (wrongType, first)  <- post(toggle, s"""{"enabled":"$marker"}""")
        (malformed, second) <- post(toggle, s"""{"enabled":"$marker"""")
        (plain, third)      <- post(toggle, marker, MediaType.text.plain)
        detail              <- wrongType.as[String]
      } yield {
        List(wrongType, malformed, plain).map(_.status) shouldBe List(Status.BadRequest, Status.BadRequest, Status.UnsupportedMediaType)
        val lines = first ++ second ++ third
        lines.filter(_.contains(marker)) shouldBe empty
        lines.count(_.contains(s"POST $toggle")) shouldBe 3
        withClue("the client still learns what it sent: ")(detail should (include("Got value") and include(marker)))
      }
    }

    "say why a request is refused, without what it held" in {
      post("/v1/auth/firebase", s"""{"firebaseJwtToken":true,"diagnosis":"$marker"}""").asserting { case (response, lines) =>
        response.status shouldBe Status.BadRequest
        lines.filter(_.contains(marker)) shouldBe empty
        lines.exists(line => line.startsWith("Request was rejected") && line.contains(".firebaseJwtToken")) shouldBe true
        lines.exists(line => line.startsWith("HTTP/1.1 400") && line.contains("body=<hidden> (rejection:static-validation-failed)")) shouldBe true
      }
    }

    "not quote a form field that is refused" in {
      for {
        lines <- Ref.of[IO, List[String]](Nil)
        route = logResult(logAction = Some((line: String) => lines.update(_ :+ line)), redaction = testMasking.requestLog) {
                  formField("age".as[Int])(age => Directives.complete(age.toString))
                }
        _      <- route.toHttpRoutes.orNotFound.run(Request[IO](Method.POST).withEntity(UrlForm("age" -> marker)))
        logged <- lines.get
      } yield {
        logged.exists(_.contains("MalformedFormFieldRejection")) shouldBe true
        logged.filter(_.contains(marker)) shouldBe empty
      }
    }
  }
}
