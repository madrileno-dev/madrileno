package madrileno.user.services

import madrileno.user.domain.{AccountObligation, UserId}
import madrileno.utils.db.transactor.DB

trait AccountObligations {
  def open(userId: UserId): DB[List[AccountObligation]]
}

trait AccountObligationsProvider {
  def accountObligations: List[AccountObligations] = Nil
}
