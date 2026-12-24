package madrileno.auth.services

import cats.effect.IO
import cats.effect.std.SecureRandom
import madrileno.auth.domain.{RefreshTokenSecret, SealedRefreshTokenSecret}
import madrileno.utils.crypto.{Hmac, SecretBox}

import java.nio.charset.StandardCharsets.UTF_8

private[services] object SuccessorSeal {
  private val KeyLabel = "refresh-token-successor".getBytes(UTF_8)

  def seal(presented: RefreshTokenSecret, successor: RefreshTokenSecret)(using SecureRandom[IO]): IO[SealedRefreshTokenSecret] =
    SecretBox.seal(keyOf(presented), successor.unwrap).map(SealedRefreshTokenSecret.apply)

  def open(presented: RefreshTokenSecret, box: SealedRefreshTokenSecret): Option[RefreshTokenSecret] =
    SecretBox.open(keyOf(presented), box.unwrap).map(RefreshTokenSecret.apply)

  private def keyOf(presented: RefreshTokenSecret): Array[Byte] = Hmac.sha256(presented.unwrap.getBytes(UTF_8), KeyLabel)
}
