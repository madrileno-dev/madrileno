package madrileno.support

import cats.effect.IO
import madrileno.user.domain.UserId
import madrileno.user.services.AccountObligations
import madrileno.utils.db.transactor.DB

class StubAccountObligations(open: UserId*) extends AccountObligations {
  override def hasOpen(userId: UserId): DB[Boolean] = IO.pure(open.contains(userId))
}
