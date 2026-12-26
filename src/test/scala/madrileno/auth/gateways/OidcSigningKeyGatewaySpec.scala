package madrileno.auth.gateways

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref}
import madrileno.support.TestCacheRuntime
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.WebSocketStreamBackend
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.{ResponseStub, WebSocketStreamBackendStub}
import sttp.model.StatusCode

import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.Base64

class OidcSigningKeyGatewaySpec extends AsyncWordSpec with AsyncIOSpec with Matchers {
  private val issuer    = "https://issuer.example.com"
  private val discovery = "/.well-known/openid-configuration"

  private val publicKey: RSAPublicKey = {
    val generator = KeyPairGenerator.getInstance("RSA")
    generator.initialize(2048)
    generator.generateKeyPair().getPublic match {
      case rsa: RSAPublicKey => rsa
      case other             => throw new IllegalStateException(s"expected an RSA key, got $other")
    }
  }

  private def base64Url(bytes: Array[Byte]): String = Base64.getUrlEncoder.withoutPadding.encodeToString(bytes)

  private def jwksJson(kid: String): String = {
    val n = base64Url(publicKey.getModulus.toByteArray.dropWhile(_ == 0))
    val e = base64Url(publicKey.getPublicExponent.toByteArray)
    s"""{"keys":[{"kid":"$kid","kty":"RSA","n":"$n","e":"$e"},{"kid":"ec-key","kty":"EC"}]}"""
  }

  private def discoveryJson(advertisedIssuer: String, jwksUri: String): String =
    s"""{"issuer":"$advertisedIssuer","jwks_uri":"$jwksUri"}"""

  private def routingBackend(calls: Ref[IO, List[String]])(respond: PartialFunction[String, String]): WebSocketStreamBackend[IO, Fs2Streams[IO]] =
    WebSocketStreamBackendStub[IO, Fs2Streams[IO]](new CatsMonadAsyncError[IO]()).whenAnyRequest
      .thenRespondF { request =>
        val path = request.uri.path.mkString("/", "/", "")
        calls.update(_ :+ path) *>
          IO.pure(respond.lift(path).fold(ResponseStub.adjust("not found", StatusCode.NotFound))(body => ResponseStub.adjust(body)))
      }

  private def lookUp(keyIds: String*)(respond: PartialFunction[String, String], jwksUri: Option[String] = None)
    : IO[(Either[Throwable, List[Option[RSAPublicKey]]], List[String])] =
    for {
      calls <- Ref.of[IO, List[String]](Nil)
      gateway = new OidcSigningKeyGateway(issuer, jwksUri, routingBackend(calls)(respond), TestCacheRuntime.unbounded)
      result <- keyIds.toList
                  .foldLeft(IO.pure(List.empty[Option[RSAPublicKey]]))((found, keyId) => found.flatMap(keys => gateway.keyFor(keyId).map(keys :+ _)))
                  .attempt
      seen <- calls.get
    } yield (result, seen)

  private def problem(result: Either[Throwable, List[Option[RSAPublicKey]]]): String = result.fold(_.getMessage, found => s"no error, but $found")

  "OidcSigningKeyGateway.keyFor" should {
    "discover the JWKS endpoint, and answer the next lookup from the cache" in {
      lookUp("kid-1", "kid-1") {
        case `discovery` => discoveryJson(issuer, s"$issuer/keys")
        case "/keys"     => jwksJson("kid-1")
      }.asserting { (result, seen) =>
        result shouldBe Right(List(Some(publicKey), Some(publicKey)))
        seen shouldBe List(discovery, "/keys")
      }
    }

    "use a configured jwks-uri without touching discovery" in {
      lookUp("kid-1")({ case "/static-keys" => jwksJson("kid-1") }, jwksUri = Some(s"$issuer/static-keys")).asserting { (result, seen) =>
        result shouldBe Right(List(Some(publicKey)))
        seen shouldBe List("/static-keys")
      }
    }

    "find nothing for a kid that is absent from the JWKS or isn't an RSA key" in {
      lookUp("kid-other", "ec-key")({ case "/static-keys" => jwksJson("kid-1") }, jwksUri = Some(s"$issuer/static-keys"))
        .asserting(_._1 shouldBe Right(List(None, None)))
    }

    "raise when discovery advertises a different issuer" in {
      lookUp("kid-1") {
        case `discovery` => discoveryJson("https://evil.example.com", s"$issuer/keys")
        case "/keys"     => jwksJson("kid-1")
      }.asserting((result, _) => problem(result) should include("issuer mismatch"))
    }

    "raise when discovery returns an unparseable jwks_uri" in {
      lookUp("kid-1") { case `discovery` => discoveryJson(issuer, "http://host:abc") }
        .asserting((result, _) => problem(result) should include("invalid jwks_uri"))
    }

    "raise when the JWKS endpoint answers with an error" in {
      lookUp("kid-1") { case `discovery` => discoveryJson(issuer, s"$issuer/keys") }
        .asserting((result, _) => result.isLeft shouldBe true)
    }

    "raise when the configured jwks-uri is invalid" in {
      lookUp("kid-1")(PartialFunction.empty, jwksUri = Some("http://host:abc"))
        .asserting((result, _) => problem(result) should include(s"OIDC issuer '$issuer': invalid jwks-uri 'http://host:abc'"))
    }
  }
}
