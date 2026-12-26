package madrileno.auth.gateways

import cats.effect.IO

import java.security.interfaces.RSAPublicKey

trait SigningKeyGateway {
  def keyFor(keyId: String): IO[Option[RSAPublicKey]]
}
