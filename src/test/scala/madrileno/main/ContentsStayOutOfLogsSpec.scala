package madrileno.main

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.{LogCapture, TestApplicationLoader}
import madrileno.utils.observability.Masking
import org.http4s.headers.{Authorization, `Content-Type`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{BasicCredentials, EntityEncoder, HttpRoutes, MediaType, Method, Request, Response, Status, Uri}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import pl.iterators.stir.server.ToHttpRoutes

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

  "the logs of a deployment that hides contents" should {
    "show the request and its outcome, but no body" in {
      post("/v1/auth/firebase?page=2", """{"firebaseJwtToken":"test-token","diagnosis":"flu"}""").asserting { case (response, lines) =>
        response.status shouldBe Status.Ok
        lines.filter(line => line.contains("flu") || line.contains("emailAddress")) shouldBe empty
        lines.exists(line => line.contains("POST /v1/auth/firebase?page=2") && line.contains("body=<hidden>")) shouldBe true
        lines.exists(line => line.startsWith("HTTP/1.1 200") && line.contains("body=<hidden>")) shouldBe true
      }
    }

    "not quote a value of a body that is refused" in {
      val toggle = "/admin/feature-flags/checkout/toggle"
      for {
        (wrongType, first)  <- post(toggle, """{"enabled":4711}""")
        (malformed, second) <- post(toggle, """{"enabled":4711""")
        (plain, third)      <- post(toggle, "4711", MediaType.text.plain)
      } yield {
        List(wrongType, malformed, plain).map(_.status) shouldBe List(Status.BadRequest, Status.BadRequest, Status.UnsupportedMediaType)
        val lines = first ++ second ++ third
        lines.filter(_.contains("4711")) shouldBe empty
        lines.count(_.contains(s"POST $toggle")) shouldBe 3
      }
    }
  }
}
