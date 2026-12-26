package madrileno.auth.routers

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import ch.qos.logback.classic.Level
import io.opentelemetry.api.OpenTelemetry
import madrileno.auth.services.JwtService
import madrileno.auth.services.JwtService.given
import madrileno.support.{LogCapture, TestData, TestGivens}
import madrileno.user.domain.AuthContext
import madrileno.utils.observability.TelemetryContext
import org.http4s.{AuthScheme, Credentials}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer

import java.time.{Duration, Instant}

class UserAuthenticatorSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  given TelemetryContext = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private def jwts(secret: String) = JwtService(JwtService.Config(secret = secret, validFor = Duration.ofMinutes(5)))
  private val ours                 = jwts("test-secret-at-least-256-bits-long-for-hs256!!")
  private val someoneElses         = jwts("other-secret-at-least-256-bits-long-for-hs256!")
  private val authenticator        = new UserAuthenticator(ours, TestGivens.fingerprinter)

  private def levelsFor(token: String): IO[List[Level]] =
    LogCapture.during(authenticator(Some(Credentials.Token(AuthScheme.Bearer, token)))).map { case (result, logged) =>
      result.isLeft shouldBe true
      logged.filter(_.getFormattedMessage.contains(TestGivens.fingerprinter(token).toString)).map(_.getLevel)
    }

  "UserAuthenticator" should {
    "log an expired token, which every client sends sooner or later, as DEBUG" in {
      levelsFor(ours.encode(AuthContext(TestData.user()), Instant.parse("2020-01-01T00:00:00Z")).toString).asserting(_ shouldBe List(Level.DEBUG))
    }

    "log a token we didn't issue as INFO" in {
      IO.realTimeInstant
        .flatMap(now => levelsFor(someoneElses.encode(AuthContext(TestData.user()), now).toString))
        .asserting(_ shouldBe List(Level.INFO))
    }
  }
}
