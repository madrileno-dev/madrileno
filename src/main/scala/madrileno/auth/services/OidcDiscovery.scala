package madrileno.auth.services

import cats.effect.IO
import io.circe.Codec
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.{UriContext, WebSocketStreamBackend}
import sttp.model.Uri

object OidcDiscovery {
  private final case class Metadata(issuer: String, jwks_uri: String) derives Codec.AsObject

  def jwksUri(issuer: String, http: WebSocketStreamBackend[IO, Fs2Streams[IO]]): IO[Uri] = {
    val discoveryUri = uri"${issuer.stripSuffix("/")}/.well-known/openid-configuration"
    SigningKeyEndpoint.get[Metadata](discoveryUri, http).flatMap {
      case (metadata, _) if metadata.issuer.stripSuffix("/") != issuer.stripSuffix("/") =>
        IO.raiseError(new IllegalStateException(s"OIDC discovery: issuer mismatch (configured '$issuer', server '${metadata.issuer}')"))
      case (metadata, _) =>
        Uri
          .parse(metadata.jwks_uri)
          .fold(err => IO.raiseError(new IllegalArgumentException(s"OIDC discovery: invalid jwks_uri '${metadata.jwks_uri}': $err")), IO.pure)
    }
  }
}
