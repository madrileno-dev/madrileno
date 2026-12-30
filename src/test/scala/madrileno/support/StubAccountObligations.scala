package madrileno.support

import cats.effect.IO
import madrileno.user.domain.{AccountObligation, UserId}
import madrileno.user.services.AccountObligations
import madrileno.utils.db.transactor.DB

class StubAccountObligations(obligations: (UserId, AccountObligation)*) extends AccountObligations {
  override def open(userId: UserId): DB[List[AccountObligation]] = IO.pure(obligations.collect { case (`userId`, obligation) => obligation }.toList)
}
