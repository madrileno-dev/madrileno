package madrileno.auth.services

import cats.effect.{IO, Ref}
import io.circe.Codec
import madrileno.utils.cache.CacheRuntime
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.WebSocketStreamBackend
import sttp.model.Uri

import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import scala.concurrent.duration.*

final class JwksProvider(
  jwksUri: IO[Uri],
  http: WebSocketStreamBackend[IO, Fs2Streams[IO]],
  cacheRuntime: CacheRuntime) {
  import JwksProvider.*

  private val cache    = cacheRuntime.expiring[Unit, Map[String, RSAPublicKey]](expireAfterWrite = 1.hour, maxSize = 1)
  private val uriCache = Ref.unsafe[IO, Option[Uri]](None)

  def keyFor(keyId: String): IO[Option[RSAPublicKey]] =
    cache.get(()).flatMap {
      case Some(keys) => IO.pure(keys.get(keyId))
      case None       => fetchJwks.flatTap(keys => cache.put((), keys)).map(_.get(keyId))
    }

  private def resolveUri: IO[Uri] =
    uriCache.get.flatMap {
      case Some(uri) => IO.pure(uri)
      case None      => jwksUri.flatTap(uri => uriCache.set(Some(uri)))
    }

  private def fetchJwks: IO[Map[String, RSAPublicKey]] =
    for {
      uri           <- resolveUri
      (document, _) <- SigningKeyEndpoint.get[JwksDocument](uri, http)
      keys          <- parseKeys(document.keys)
    } yield keys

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

object JwksProvider {
  private final case class JwksDocument(keys: List[Jwk]) derives Codec.AsObject
  private final case class Jwk(
    kid: Option[String],
    kty: String,
    n: Option[String],
    e: Option[String])
      derives Codec.AsObject
}
