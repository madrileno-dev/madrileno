package madrileno.main

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import ch.qos.logback.classic.spi.ILoggingEvent
import madrileno.auth.domain.{FirebaseJwt, VerifiedExternalToken}
import madrileno.auth.routers.dto.{AuthWithFirebaseRequest, AuthenticatedResponse}
import madrileno.support.{LogCapture, TestApplicationLoader, TestData}
import madrileno.user.domain.FullName
import madrileno.user.routers.dto.UserDto
import madrileno.utils.json.JsonProtocol.*
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{AuthScheme, Credentials, HttpRoutes, Method, Request, Response, Uri}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import pl.iterators.stir.server.ToHttpRoutes

import java.util.UUID

class PersonalDataStaysOutOfLogsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestApplicationLoader {

  override val firebaseToken: VerifiedExternalToken =
    TestData.verifiedExternalToken(fullName = Some(FullName(s"Ann ${UUID.randomUUID()}")))

  private val email    = firebaseToken.profile.emailAddress.fold("")(_.toString)
  private val fullName = firebaseToken.profile.fullName.fold("")(_.toString)

  private lazy val routes: IO[HttpRoutes[IO]] = WebSocketBuilder2[IO].map(application.routes(_).toHttpRoutes).memoize.flatten

  private def call(request: Request[IO]): IO[Response[IO]] =
    routes.flatMap(_.orNotFound.run(request)).flatMap(_.toStrict(None))

  private def signIn: IO[AuthenticatedResponse] =
    call(Request[IO](Method.POST, Uri.unsafeFromString("/v1/auth/firebase")).withEntity(AuthWithFirebaseRequest(FirebaseJwt("test-token"))))
      .flatMap(_.as[AuthenticatedResponse])

  private def getAs(session: AuthenticatedResponse, path: String): IO[Response[IO]] =
    call(Request[IO](Method.GET, Uri.unsafeFromString(path)).putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, session.jwt.unwrap))))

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
  }
}
