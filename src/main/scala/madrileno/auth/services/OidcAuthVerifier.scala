package madrileno.auth.services

import madrileno.auth.domain.Provider
import madrileno.auth.gateways.SigningKeyGateway
import pureconfig.ConfigReader

final case class OidcProviderConfig(
  issuer: String,
  audience: String,
  jwksUri: Option[String])
    derives ConfigReader

object OidcAuthVerifier {
  def apply(
    provider: Provider,
    config: OidcProviderConfig,
    signingKeyGateway: SigningKeyGateway
  ): ExternalAuthVerifier = {
    val audience = config.audience.split(",").iterator.map(_.trim).filter(_.nonEmpty).toSet
    require(audience.nonEmpty, s"oidc provider '$provider' must declare a non-empty audience")
    new Rs256TokenVerifier(provider, config.issuer, audience, signingKeyGateway)
  }
}
