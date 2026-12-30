package madrileno.user.domain

import pl.iterators.kebs.opaque.Opaque

opaque type AccountObligation = String
object AccountObligation extends Opaque[AccountObligation, String] {
  private val Pattern                                                     = "^[a-z][a-z0-9]*(-[a-z0-9]+)*$".r
  override def validate(value: String): Either[String, AccountObligation] =
    if (Pattern.matches(value)) Right(value) else Left("AccountObligation must be a kebab-case code")
}
