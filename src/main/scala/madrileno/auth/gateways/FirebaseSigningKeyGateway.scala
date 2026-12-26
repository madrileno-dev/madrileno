package madrileno.auth.gateways

import cats.effect.{Clock, IO, Ref}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{UriContext, WebSocketStreamBackend}
import sttp.model.Header

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.security.cert.CertificateFactory
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import scala.util.matching.Regex

final class FirebaseSigningKeyGateway(http: WebSocketStreamBackend[IO, Fs2Streams[IO]]) extends SigningKeyGateway {
  import FirebaseSigningKeyGateway.*

  private val certsUri = uri"https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com"
  private val cache    = Ref.unsafe[IO, Option[CachedCerts]](None)

  override def keyFor(keyId: String): IO[Option[RSAPublicKey]] =
    Clock[IO].realTimeInstant.flatMap { now =>
      cache.get.flatMap {
        case Some(cached) if cached.expiresAt.isAfter(now) => IO.pure(cached.keys.get(keyId))
        case _                                             => fetchCertificates.flatTap(fresh => cache.set(Some(fresh))).map(_.keys.get(keyId))
      }
    }

  private def fetchCertificates: IO[CachedCerts] =
    for {
      (pemByKid, headers) <- SigningKeyEndpoint.get[Map[String, String]](certsUri, http)
      keys                <- parseCertificates(pemByKid)
      fetchedAt           <- Clock[IO].realTimeInstant
    } yield CachedCerts(fetchedAt.plusSeconds(extractMaxAge(headers)), keys)

  private def parseCertificates(pemByKid: Map[String, String]): IO[Map[String, RSAPublicKey]] =
    IO.delay {
      pemByKid.map { (keyId, pem) =>
        CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(pem.getBytes(UTF_8))).getPublicKey match {
          case rsa: RSAPublicKey => keyId -> rsa
          case other             => throw new IllegalStateException(s"Firebase signing certificate '$keyId' is not RSA (${other.getAlgorithm})")
        }
      }
    }

  private def extractMaxAge(headers: Seq[Header]): Long = {
    val cacheControl = headers.find(_.name.equalsIgnoreCase("Cache-Control")).map(_.value).getOrElse("")
    maxAgeRegex.findFirstMatchIn(cacheControl).flatMap(m => m.group(1).toLongOption).getOrElse(fallbackMaxAgeSeconds)
  }
}

object FirebaseSigningKeyGateway {
  private val maxAgeRegex: Regex          = """max-age\s*=\s*(\d+)""".r
  private val fallbackMaxAgeSeconds: Long = 3600L

  private final case class CachedCerts(expiresAt: Instant, keys: Map[String, RSAPublicKey])
}
