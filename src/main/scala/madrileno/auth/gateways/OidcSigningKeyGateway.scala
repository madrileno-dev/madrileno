package madrileno.auth.gateways

import cats.effect.{IO, Ref}
import io.circe.Codec
import madrileno.utils.cache.CacheRuntime
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{UriContext, WebSocketStreamBackend}
import sttp.model.Uri

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import scala.concurrent.duration.*

final class OidcSigningKeyGateway(
  issuer: String,
  configuredJwksUri: Option[String],
  http: WebSocketStreamBackend[IO, Fs2Streams[IO]],
  cacheRuntime: CacheRuntime)
    extends SigningKeyGateway {
  import OidcSigningKeyGateway.*

  private val cache         = cacheRuntime.expiring[Unit, Map[String, RSAPublicKey]](expireAfterWrite = 1.hour, maxSize = 1)
  private val discoveredUri = Ref.unsafe[IO, Option[Uri]](None)

  override def keyFor(keyId: String): IO[Option[RSAPublicKey]] =
    cache.get(()).flatMap {
      case Some(keys) => IO.pure(keys.get(keyId))
      case None       => fetchJwks.flatTap(keys => cache.put((), keys)).map(_.get(keyId))
    }

  private def fetchJwks: IO[Map[String, RSAPublicKey]] =
    for {
      uri           <- jwksUri
      (document, _) <- SigningKeyEndpoint.get[JwksDocument](uri, http)
      keys          <- parseKeys(document.keys)
    } yield keys

  private def jwksUri: IO[Uri] =
    configuredJwksUri match {
      case Some(uri) => parseUri(uri, s"OIDC issuer '$issuer': invalid jwks-uri")
      case None      =>
        discoveredUri.get.flatMap {
          case Some(uri) => IO.pure(uri)
          case None      => discoverJwksUri.flatTap(uri => discoveredUri.set(Some(uri)))
        }
    }

  private def discoverJwksUri: IO[Uri] =
    SigningKeyEndpoint.get[ProviderMetadata](uri"${issuer.stripSuffix("/")}/.well-known/openid-configuration", http).flatMap {
      case (metadata, _) if metadata.issuer.stripSuffix("/") != issuer.stripSuffix("/") =>
        IO.raiseError(new IllegalStateException(s"OIDC discovery: issuer mismatch (configured '$issuer', server '${metadata.issuer}')"))
      case (metadata, _) => parseUri(metadata.jwks_uri, "OIDC discovery: invalid jwks_uri")
    }

  private def parseUri(uri: String, problem: String): IO[Uri] =
    IO.fromEither(Uri.parse(uri).left.map(err => new IllegalArgumentException(s"$problem '$uri': $err")))

  private def parseKeys(jwks: List[Jwk]): IO[Map[String, RSAPublicKey]] =
    IO.delay {
      jwks.collect { case Jwk(Some(kid), "RSA", Some(n), Some(e)) =>
        val modulus  = new BigInteger(1, Base64.getUrlDecoder.decode(n))
        val exponent = new BigInteger(1, Base64.getUrlDecoder.decode(e))
        KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent)) match {
          case rsa: RSAPublicKey => kid -> rsa
          case other             => throw new IllegalStateException(s"JWKS key '$kid' is not RSA (${other.getAlgorithm})")
        }
      }.toMap
    }
}

object OidcSigningKeyGateway {
  private final case class ProviderMetadata(issuer: String, jwks_uri: String) derives Codec.AsObject
  private final case class JwksDocument(keys: List[Jwk]) derives Codec.AsObject
  private final case class Jwk(
    kid: Option[String],
    kty: String,
    n: Option[String],
    e: Option[String])
      derives Codec.AsObject
}
