package madrileno.auth.services

import io.circe.{Encoder, parser}
import madrileno.auth.services.JwtService.given
import madrileno.support.TestData
import madrileno.user.domain.AuthContext
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}
import java.util.Base64

class JwtServiceSpec extends AnyWordSpec with Matchers {
  private val config  = JwtService.Config(secret = "test-secret-at-least-256-bits-long-for-hs256!!", validFor = Duration.ofMinutes(5))
  private val service = JwtService(config)

  private val testUser    = TestData.user()
  private val authContext = AuthContext(testUser)

  "JwtService" should {
    "encode and decode a valid token" in {
      val now = Instant.now()
      val jwt = service.encode(authContext, now)

      service.decode[AuthContext](jwt.toString) match {
        case DecodingResult.Decoded(decoded) =>
          decoded shouldBe authContext
        case other => fail(s"Expected Decoded, got $other")
      }
    }

    "set expiration based on validFor config" in {
      val now         = Instant.now()
      val jwt         = service.encode(authContext, now)
      val expectedExp = now.plus(config.validFor).getEpochSecond

      val parts       = jwt.toString.split('.')
      val payloadJson = new String(Base64.getUrlDecoder.decode(parts(1)), StandardCharsets.UTF_8)
      val exp         = parser.parse(payloadJson).flatMap(_.hcursor.get[Long]("exp")) match {
        case Right(value) => value
        case Left(error)  => fail(s"Failed to parse exp claim: $error")
      }

      exp shouldBe expectedExp
    }

    "reject an expired token" in {
      val past = Instant.parse("2020-01-01T00:00:00Z")
      val jwt  = service.encode(authContext, past)

      service.decode[AuthContext](jwt.toString) match {
        case DecodingResult.Expired(_) => succeed
        case other                     => fail(s"Expected Expired, got $other")
      }
    }

    "reject a token signed with a different secret" in {
      val otherConfig  = JwtService.Config(secret = "different-secret-also-at-least-256-bits-long!!!", validFor = Duration.ofMinutes(5))
      val otherService = JwtService(otherConfig)

      val now = Instant.now()
      val jwt = otherService.encode(authContext, now)

      service.decode[AuthContext](jwt.toString) match {
        case DecodingResult.InvalidToken(_) => succeed
        case other                          => fail(s"Expected InvalidToken, got $other")
      }
    }

    "reject a malformed token" in {
      service.decode[AuthContext]("not.a.valid.jwt") match {
        case DecodingResult.InvalidToken(_) => succeed
        case other                          => fail(s"Expected InvalidToken, got $other")
      }
    }

    "return ParsingFailure for a valid JWT with wrong payload structure" in {
      val now = Instant.now()
      val jwt = service.encode("just a string", now)(using Encoder.encodeString)

      service.decode[AuthContext](jwt.toString) match {
        case DecodingResult.ParsingFailure(_) => succeed
        case other                            => fail(s"Expected ParsingFailure, got $other")
      }
    }
  }
}
