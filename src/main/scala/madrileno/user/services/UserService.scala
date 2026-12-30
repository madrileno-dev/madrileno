package madrileno.user.services

import cats.effect.{Clock, IO}
import cats.syntax.all.*
import madrileno.user.domain.{AccountObligation, User, UserAccountDeleted, UserId}
import madrileno.user.repositories.UserRepository
import madrileno.utils.db.transactor.Transactor
import madrileno.utils.events.outbox.Outbox
import madrileno.utils.observability.{LoggingSupport, TelemetryContext}
import pl.iterators.sealedmonad.syntax.*

class UserService(
  userRepository: UserRepository,
  accountObligations: List[AccountObligations],
  outbox: Outbox,
  transactor: Transactor
)(using
  TelemetryContext,
  Clock[IO])
    extends LoggingSupport {
  def getCurrentUser(userId: UserId): IO[Option[User]] =
    transactor.inSession(userRepository.find(userId))

  def deleteAccount(userId: UserId): IO[DeleteAccountResult] =
    transactor
      .inTransaction {
        (for {
          now <- Clock[IO].realTimeInstant.seal
          _   <- userRepository.findForUpdate(userId).valueOr[DeleteAccountResult](DeleteAccountResult.AlreadyDeleted)
          _   <- accountObligations.flatTraverse(_.open(userId)).seal.ensureOr(_.isEmpty, DeleteAccountResult.HasOpenObligations(_))
          _   <- userRepository.anonymize(userId, now).seal
          _   <- outbox.publishTransactionally(UserAccountDeleted(userId)).seal
        } yield DeleteAccountResult.Deleted).run
      }
      .flatTap {
        case DeleteAccountResult.Deleted                                                    => logger.info(s"account deleted: $userId")
        case DeleteAccountResult.AlreadyDeleted | _: DeleteAccountResult.HasOpenObligations => IO.unit
      }
}

enum DeleteAccountResult {
  case Deleted
  case AlreadyDeleted
  case HasOpenObligations(obligations: List[AccountObligation])
}
