package madrileno.support

import cats.effect.{IO, Ref, Resource}
import fs2.Stream
import madrileno.utils.db.transactor.{DB, DBInTransaction, NoOpenSession, Transactor}
import skunk.data.{Identifier, Notification}

import java.net.ConnectException

final class SwitchedTransactor(
  delegate: Transactor,
  down: Ref[IO, Boolean],
  refused: Ref[IO, Int])
    extends Transactor {
  private def unlessDown[A](io: IO[A]): IO[A] =
    down.get.flatMap(if (_) refused.update(_ + 1) *> IO.raiseError(new ConnectException("Connection refused")) else io)

  override def inTransaction[A](f: DBInTransaction[A])(using NoOpenSession): IO[A]                         = unlessDown(delegate.inTransaction(f))
  override def inSession[A](f: DB[A])(using NoOpenSession): IO[A]                                          = unlessDown(delegate.inSession(f))
  override def notify(channel: Identifier, payload: String): IO[Unit]                                      = delegate.notify(channel, payload)
  override def listen(channel: Identifier, maxQueued: Int): Resource[IO, Stream[IO, Notification[String]]] = delegate.listen(channel, maxQueued)
}
