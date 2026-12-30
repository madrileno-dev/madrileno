package madrileno.user.services

import madrileno.user.domain.UserId
import madrileno.utils.db.transactor.DB

trait AccountObligations {
  def hasOpen(userId: UserId): DB[Boolean]
}

trait AccountObligationsProvider {
  def accountObligations: List[AccountObligations] = Nil
}
