package madrileno.user.domain

import java.net.URI

final case class AuthContext(
  userId: UserId,
  fullName: Option[FullName],
  avatarUrl: Option[URI],
  emailVerified: Boolean)

object AuthContext {
  def apply(user: User): AuthContext = {
    AuthContext(user.id, user.fullName, user.avatarUrl, user.emailVerified)
  }
}
