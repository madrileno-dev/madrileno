package madrileno.main

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import ch.qos.logback.classic.spi.ILoggingEvent
import madrileno.auth.domain.{FirebaseJwt, VerifiedExternalToken}
import madrileno.auth.routers.dto.{AuthWithFirebaseRequest, AuthWithOidcRequest, AuthenticatedResponse}
import madrileno.support.{LogCapture, TestApplicationLoader, TestData}
import madrileno.user.domain.FullName
import madrileno.user.routers.dto.UserDto
import madrileno.utils.json.JsonProtocol.*
import org.http4s.headers.{Authorization, `Content-Type`}
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{AuthScheme, Credentials, EntityEncoder, HttpRoutes, MediaType, Method, Request, Response, Uri}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import pl.iterators.stir.server.ToHttpRoutes

class PersonalDataStaysOutOfLogsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestApplicationLoader {

  override val firebaseToken: VerifiedExternalToken =
    TestData.verifiedExternalToken(fullName = Some(FullName(s"Ann ${TestData.randomUuid()}")))

  private val email    = firebaseToken.profile.emailAddress.fold("")(_.toString)
  private val fullName = firebaseToken.profile.fullName.fold("")(_.toString)

  private lazy val routes: IO[HttpRoutes[IO]] = WebSocketBuilder2[IO].map(application.routes(_).toHttpRoutes).memoize.flatten

  private def call(request: Request[IO]): IO[Response[IO]] =
    routes.flatMap(_.orNotFound.run(request)).flatMap(_.toStrict(None))

  private def signIn: IO[AuthenticatedResponse] =
    call(Request[IO](Method.POST, Uri.unsafeFromString("/v1/auth/firebase")).withEntity(AuthWithFirebaseRequest(FirebaseJwt("test-token"))))
      .flatMap(_.as[AuthenticatedResponse])

  private def signInWithOidc: IO[AuthenticatedResponse] =
    call(Request[IO](Method.POST, Uri.unsafeFromString("/v1/auth/oidc/test-oidc")).withEntity(AuthWithOidcRequest("test-token")))
      .flatMap(_.as[AuthenticatedResponse])

  private def getAs(session: AuthenticatedResponse, path: String): IO[Response[IO]] = requestAs(session, Method.GET, path)

  private def requestAs(
    session: AuthenticatedResponse,
    method: Method,
    path: String
  ): IO[Response[IO]] =
    call(Request[IO](method, Uri.unsafeFromString(path)).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, session.jwt.unwrap))))

  private def postJson(path: String, body: String): IO[Response[IO]] =
    call(
      Request[IO](Method.POST, Uri.unsafeFromString(path))
        .withEntity(body)(using EntityEncoder.stringEncoder)
        .withContentType(`Content-Type`(MediaType.application.json))
    )

  private def userOf(event: ILoggingEvent): Option[String] = Option(event.getMDCPropertyMap.get("user_id"))

  private def messages(logged: List[ILoggingEvent]): List[String] = logged.map(_.getFormattedMessage)

  "the logs" should {
    "say which user a request was about without a name or an email" in {
      LogCapture
        .during(for {
          session <- signIn
          me      <- getAs(session, s"/v1/users/me?email=$email&page=2").flatMap(_.as[UserDto])
          _       <- getAs(session, s"/v1/nothing/$email")
        } yield me)
        .asserting { case (me, logged) =>
          val lines = messages(logged)
          (me.fullName.fold("")(_.toString), me.emailAddress.fold("")(_.toString)) shouldBe (fullName, email)
          lines.filter(line => line.contains(email) || line.contains(fullName)) shouldBe empty
          lines.exists(_.contains("\"emailAddress\":\"REDACTED\"")) shouldBe true
          lines.exists(_.contains("page=2")) shouldBe true
          lines.exists(line => line.contains("Created new user") && line.contains(me.id.toString)) shouldBe true
        }
    }

    "say that a personal field of a body is empty" in {
      LogCapture
        .during(postJson("/v1/auth/firebase", """{"jwt":"test-token","email":null,"tokens":[],"phone":"+48 601 222 333"}"""))
        .asserting { case (_, logged) =>
          messages(logged).exists(_.contains(""""email":null,"tokens":[],"phone":"REDACTED"""")) shouldBe true
        }
    }

    "hide a secret in a body that is broken, or too long to log whole" in {
      val long = s"""{"password":"s3cret-3","padding":"${"x" * 100000}","token":"s3cret-4"}"""
      LogCapture
        .during(postJson("/v1/auth/firebase", """{"password":"s3cret-5","id":7""") *> postJson("/v1/auth/firebase", long))
        .asserting { case (_, logged) =>
          messages(logged).filter(_.contains("s3cret")) shouldBe empty
          messages(logged).count(_.contains("""{"password":"REDACTED","""")) should be >= 2
        }
    }

    "hide a secret in the text of a body, in a link or in JSON kept as a string" in {
      val body = """{"jwt":"test-token","link":"https://app.example/reset?token=s3cret-1&page=2","raw":"{\"password\":\"s3cret-2\"}"}"""
      LogCapture
        .during(postJson("/v1/auth/firebase", body))
        .asserting { case (_, logged) =>
          val lines = messages(logged)
          lines.filter(_.contains("s3cret")) shouldBe empty
          lines.exists(_.contains("https://app.example/reset?token=REDACTED&page=2")) shouldBe true
        }
    }

    "carry the id of the signed-in user on the lines that services write" in {
      val session = TestData.randomUuid()
      LogCapture
        .during(for {
          ann   <- signIn
          annId <- getAs(ann, "/v1/users/me").flatMap(_.as[UserDto]).map(_.id.toString)
          _     <- requestAs(ann, Method.DELETE, s"/v1/auth/sessions/$session")
        } yield annId)
        .asserting { case (annId, logged) =>
          logged.filter(_.getFormattedMessage.startsWith(s"Session $session")).map(userOf) shouldBe List(Some(annId))
        }
    }

    "carry the id of the signed-in user, and of nobody else" in {
      LogCapture
        .during(for {
          ann       <- signIn
          bob       <- signInWithOidc
          annId     <- getAs(ann, "/v1/users/me?caller=ann").flatMap(_.as[UserDto]).map(_.id.toString)
          bobId     <- getAs(bob, "/v1/users/me?caller=bob").flatMap(_.as[UserDto]).map(_.id.toString)
          _         <- getAs(ann, "/v1/nothing?caller=ann")
          signedOut <- call(Request[IO](Method.GET, Uri.unsafeFromString("/v1/health-check"))).flatMap(_.bodyText.compile.string)
        } yield (annId, bobId, signedOut))
        .asserting { case ((annId, bobId, signedOut), logged) =>
          annId should not be bobId
          def usersOf(status: Int, text: String): List[Option[String]] =
            logged.filter(event => event.getFormattedMessage.startsWith(s"HTTP/1.1 $status") && event.getFormattedMessage.contains(text)).map(userOf)

          usersOf(200, annId) shouldBe List(Some(annId))
          usersOf(200, bobId) shouldBe List(Some(bobId))
          usersOf(404, "").filter(user => user.contains(annId) || user.contains(bobId)) shouldBe List(Some(annId))
          signedOut should not be empty
          usersOf(200, signedOut).distinct shouldBe List(None)
        }
    }
  }
}
