package madrileno.auth.services

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import madrileno.auth.domain.{ExternalAuthToken, ExternalProfile, Provider, ProviderUserId}
import madrileno.auth.gateways.SigningKeyGateway
import madrileno.user.domain.{EmailAddress, FullName}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.io.IOException
import java.security.KeyPairGenerator
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.time.Instant

class Rs256TokenVerifierSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {
  private val issuer       = "https://issuer.example.com"
  private val audience     = "test-audience"
  private val providerName = Provider("test")
  private val testKid      = "test-kid"

  private val (publicKey, privateKey) = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    val pair = generator.generateKeyPair()
    val pub  = pair.getPublic match {
      case rsa: RSAPublicKey => rsa
      case other             => throw new IllegalStateException(s"expected RSAPublicKey, got ${other.getAlgorithm}")
    }
    val priv = pair.getPrivate match {
      case rsa: RSAPrivateKey => rsa
      case other              => throw new IllegalStateException(s"expected RSAPrivateKey, got ${other.getAlgorithm}")
    }
    (pub, priv)
  }

  private val knownKey: SigningKeyGateway = _ => IO.pure(Some(publicKey))
  private val defaultAlgorithm            = Algorithm.RSA256(publicKey, privateKey)

  private def verifier(
    iss: String = issuer,
    aud: Set[String] = Set(audience),
    signingKeyGateway: SigningKeyGateway = knownKey
  ): Rs256TokenVerifier =
    new Rs256TokenVerifier(providerName, iss, aud, signingKeyGateway)

  private def signedToken(
    sub: String = "user-123",
    iss: String = issuer,
    aud: List[String] = List(audience),
    azp: Option[String] = None,
    issuedAt: Instant = Instant.now(),
    expiresAt: Instant = Instant.now().plusSeconds(300),
    kid: String = testKid,
    name: Option[String] = None,
    email: Option[String] = None,
    emailVerified: Option[Boolean] = None,
    picture: Option[String] = None,
    algorithm: Algorithm = defaultAlgorithm
  ): ExternalAuthToken = {
    val builder = JWT
      .create()
      .withKeyId(kid)
      .withIssuer(iss)
      .withSubject(sub)
      .withAudience(aud*)
      .withIssuedAt(issuedAt)
      .withExpiresAt(expiresAt)
    azp.foreach(builder.withClaim("azp", _))
    name.foreach(builder.withClaim("name", _))
    email.foreach(builder.withClaim("email", _))
    emailVerified.foreach(v => builder.withClaim("email_verified", java.lang.Boolean.valueOf(v)))
    picture.foreach(builder.withClaim("picture", _))
    ExternalAuthToken(builder.sign(algorithm))
  }

  "Rs256TokenVerifier" should {
    "accept a well-formed token and surface OIDC claims" in {
      val token = signedToken(
        sub = "alice-uid",
        name = Some("Alice"),
        email = Some("alice@example.com"),
        emailVerified = Some(true),
        picture = Some("https://example.com/avatar.png")
      )
      verifier().verifyToken(token).asserting {
        case Right(v) =>
          v.provider shouldBe providerName
          v.providerUserId shouldBe ProviderUserId("alice-uid")
          v.profile.fullName shouldBe Some(FullName("Alice"))
          v.profile.emailAddress shouldBe Some(EmailAddress("alice@example.com"))
          v.profile.emailVerified shouldBe true
        case Left(t) => fail(s"expected Right, got Left($t)")
      }
    }

    "leave out optional claims it can't use instead of refusing the login" in {
      val token = signedToken(name = Some(" "), email = Some("no-address"), emailVerified = Some(true), picture = Some("not a url"))
      verifier().verifyToken(token).asserting(_.map(_.profile) shouldBe Right(ExternalProfile(None, None, emailVerified = false, None)))
    }

    "default email_verified to false when the claim is absent" in {
      verifier().verifyToken(signedToken(email = Some("nobody@example.com"))).asserting {
        case Right(v) => v.profile.emailVerified shouldBe false
        case Left(t)  => fail(s"expected Right, got Left($t)")
      }
    }

    "reject a token whose issuer does not match" in {
      verifier(iss = "https://other.example.com").verifyToken(signedToken()).asserting(_.isLeft shouldBe true)
    }

    "reject a token whose audience does not intersect the configured set" in {
      verifier(aud = Set("other-audience")).verifyToken(signedToken()).asserting(_.isLeft shouldBe true)
    }

    "accept a multi-audience token when azp matches the configured audience" in {
      val token = signedToken(aud = List("other-audience", audience), azp = Some(audience))
      verifier(aud = Set(audience)).verifyToken(token).asserting(_.isRight shouldBe true)
    }

    "reject a multi-audience token that omits the azp claim" in {
      val token = signedToken(aud = List("other-audience", audience))
      verifier(aud = Set(audience)).verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject a token whose azp claim is not in the configured audience" in {
      val token = signedToken(aud = List(audience), azp = Some("other-audience"))
      verifier(aud = Set(audience)).verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject a token signed with a different key" in {
      val otherGenerator = KeyPairGenerator.getInstance("RSA")
      otherGenerator.initialize(2048)
      val otherPriv = otherGenerator.generateKeyPair().getPrivate match {
        case rsa: RSAPrivateKey => rsa
        case other              => throw new IllegalStateException(s"expected RSAPrivateKey, got ${other.getAlgorithm}")
      }
      val token = signedToken(algorithm = Algorithm.RSA256(publicKey, otherPriv))
      verifier().verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject an expired token" in {
      val token = signedToken(issuedAt = Instant.parse("2020-01-01T00:00:00Z"), expiresAt = Instant.parse("2020-01-01T00:05:00Z"))
      verifier().verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject a token without an iat claim" in {
      val token = ExternalAuthToken(
        JWT
          .create()
          .withKeyId(testKid)
          .withIssuer(issuer)
          .withSubject("no-iat")
          .withAudience(audience)
          .withExpiresAt(Instant.now().plusSeconds(300))
          .sign(defaultAlgorithm)
      )
      verifier().verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject a token without an exp claim" in {
      val token = ExternalAuthToken(
        JWT
          .create()
          .withKeyId(testKid)
          .withIssuer(issuer)
          .withSubject("no-exp")
          .withAudience(audience)
          .withIssuedAt(Instant.now())
          .sign(defaultAlgorithm)
      )
      verifier().verifyToken(token).asserting(_.isLeft shouldBe true)
    }

    "reject a token whose signing key is unknown" in {
      verifier(signingKeyGateway = _ => IO.none)
        .verifyToken(signedToken())
        .asserting(_.left.map(_.getMessage) shouldBe Left("test ID token: unknown signing key id 'test-kid'"))
    }

    "raise, not reject the token, when the signing key can't be looked up" in {
      verifier(signingKeyGateway = _ => IO.raiseError(new IOException("connection reset")))
        .verifyToken(signedToken())
        .attempt
        .asserting(_.left.map(_.getMessage) shouldBe Left("connection reset"))
    }

    "reject a malformed token without looking up a key" in {
      verifier(signingKeyGateway = _ => IO.raiseError(new IOException("not reached")))
        .verifyToken(ExternalAuthToken("not-a-jwt"))
        .asserting(_.isLeft shouldBe true)
    }
  }
}
