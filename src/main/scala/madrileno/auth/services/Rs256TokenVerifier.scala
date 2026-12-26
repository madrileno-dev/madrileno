package madrileno.auth.services

import cats.effect.IO
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.DecodedJWT
import io.circe.parser
import madrileno.auth.domain.*
import madrileno.auth.gateways.SigningKeyGateway
import madrileno.user.domain.*

import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.security.interfaces.{RSAPrivateKey, RSAPublicKey}
import java.util.Base64
import scala.jdk.CollectionConverters.*
import scala.util.Try

final class Rs256TokenVerifier(
  provider: Provider,
  issuer: String,
  audience: Set[String],
  signingKeyGateway: SigningKeyGateway,
  leewaySeconds: Long = 30L)
    extends ExternalAuthVerifier {

  override def verifyToken(token: ExternalAuthToken): IO[Either[Throwable, VerifiedExternalToken]] =
    signingKeyId(token) match {
      case Left(rejected) => IO.pure(Left(rejected))
      case Right(keyId) => signingKeyGateway.keyFor(keyId).map(_.toRight(badToken(s"unknown signing key id '$keyId'")).flatMap(verifyWith(token, _)))
    }

  private def signingKeyId(token: ExternalAuthToken): Either[Throwable, String] =
    for {
      unverified <- Try(JWT.decode(token)).toEither
      keyId      <- Option(unverified.getKeyId).filter(_.nonEmpty).toRight(badToken("missing 'kid' header"))
      _          <- Either.cond(unverified.getAlgorithm == "RS256", (), badToken(s"unexpected signature algorithm '${unverified.getAlgorithm}'"))
    } yield keyId

  private def verifyWith(token: ExternalAuthToken, publicKey: RSAPublicKey): Either[Throwable, VerifiedExternalToken] =
    for {
      verified <- Try(
                    JWT
                      .require(rsa256(publicKey))
                      .withIssuer(issuer)
                      .acceptLeeway(leewaySeconds)
                      .withClaimPresence("iat")
                      .withClaimPresence("exp")
                      .build()
                      .verify(token)
                  ).toEither
      tokenAudience = Option(verified.getAudience).map(_.asScala.toSet).getOrElse(Set.empty[String])
      azp           = nonEmptyClaim(verified, "azp")
      _ <- Either.cond(audience.isEmpty || tokenAudience.exists(audience), (), badToken(s"audience $tokenAudience does not include any of $audience"))
      _ <- Either.cond(tokenAudience.size <= 1 || azp.isDefined, (), badToken("multi-audience token requires an 'azp' claim"))
      _ <- Either.cond(azp.forall(audience), (), badToken(s"'azp' claim '${azp.getOrElse("")}' is not in configured audience $audience"))
      subject <- Option(verified.getSubject).filter(_.nonEmpty).toRight(badToken("missing 'sub' claim"))
      claims  <- parser.parse(new String(Base64.getUrlDecoder.decode(verified.getPayload), UTF_8))
    } yield VerifiedExternalToken(provider, ProviderUserId(subject), Credential(subject), profileOf(verified), Metadata(claims))

  private def profileOf(verified: DecodedJWT): ExternalProfile = {
    val email = nonEmptyClaim(verified, "email").flatMap(EmailAddress.validate(_).toOption)
    ExternalProfile(
      fullName = nonEmptyClaim(verified, "name").flatMap(FullName.validate(_).toOption),
      emailAddress = email,
      emailVerified = email.isDefined && Option(verified.getClaim("email_verified").asBoolean).exists(_.booleanValue),
      avatarUrl = nonEmptyClaim(verified, "picture").flatMap(picture => Try(URI.create(picture)).toOption)
    )
  }

  private def nonEmptyClaim(verified: DecodedJWT, name: String): Option[String] =
    Option(verified.getClaim(name).asString).filter(_.nonEmpty)

  private def rsa256(publicKey: RSAPublicKey): Algorithm =
    Algorithm.RSA256(publicKey, Option.empty[RSAPrivateKey].orNull)

  private def badToken(reason: String): Throwable =
    new IllegalArgumentException(s"$provider ID token: $reason")
}
