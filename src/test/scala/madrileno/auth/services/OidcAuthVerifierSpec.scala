package madrileno.auth.services

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import madrileno.auth.domain.{ExternalAuthToken, Provider}
import madrileno.auth.gateways.SigningKeyGateway
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.security.KeyPairGenerator
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.time.Instant

class OidcAuthVerifierSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {
  private val issuer   = "https://issuer.example.com"
  private val provider = Provider("example")

  private val (publicKey, privateKey) = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    val pair = generator.generateKeyPair()
    (pair.getPublic, pair.getPrivate) match {
      case (pub: RSAPublicKey, priv: RSAPrivateKey) => (pub, priv)
      case other                                    => throw new IllegalStateException(s"expected RSA key pair, got $other")
    }
  }

  private val signingKeyGateway: SigningKeyGateway = keyId => IO.pure(Option.when(keyId == "kid-1")(publicKey))

  private def signed(kid: String, audience: String): ExternalAuthToken = {
    val now = Instant.now()
    ExternalAuthToken(
      JWT
        .create()
        .withKeyId(kid)
        .withIssuer(issuer)
        .withAudience(audience)
        .withSubject("subject-1")
        .withIssuedAt(now)
        .withExpiresAt(now.plusSeconds(300))
        .sign(Algorithm.RSA256(publicKey, privateKey))
    )
  }

  private def verifier(audience: String): ExternalAuthVerifier =
    OidcAuthVerifier(provider, OidcProviderConfig(issuer = issuer, audience = audience, jwksUri = None), signingKeyGateway)

  "OidcAuthVerifier" should {
    "accept a token for any of the configured audiences, and no other" in {
      for {
        web    <- verifier("web-client, mobile-client").verifyToken(signed("kid-1", "web-client"))
        mobile <- verifier("web-client, mobile-client").verifyToken(signed("kid-1", "mobile-client"))
        other  <- verifier("web-client, mobile-client").verifyToken(signed("kid-1", "other-client"))
      } yield {
        List(web, mobile).map(_.map(_.providerUserId.unwrap)) shouldBe List(Right("subject-1"), Right("subject-1"))
        other.isLeft shouldBe true
      }
    }

    "reject a token signed with a key the provider doesn't have" in {
      verifier("web-client")
        .verifyToken(signed("kid-other", "web-client"))
        .asserting(_.left.map(_.getMessage) shouldBe Left("example ID token: unknown signing key id 'kid-other'"))
    }

    "refuse an empty audience" in {
      IO(verifier(" , ")).attempt
        .asserting(_.left.map(_.getMessage).left.toOption.getOrElse("") should include("non-empty audience"))
    }
  }
}
