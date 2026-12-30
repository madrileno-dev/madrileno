package madrileno.support

import cats.effect.{Deferred, IO}
import madrileno.utils.db.transactor.{DBInTransaction, Transactor}
import skunk.Session
import skunk.codec.all.int4
import skunk.implicits.*

import scala.concurrent.duration.*

object OpenTransaction {

  def blocks[A](transactor: Transactor)(first: DBInTransaction[Unit])(second: IO[A]): IO[A] =
    for {
      done   <- Deferred[IO, Unit]
      commit <- Deferred[IO, Unit]
      holding = transactor.inTransaction(first *> done.complete(()) *> commit.get).guarantee(done.complete(()).void)
      release = commit.complete(()).void
      result <- holding.background.use { held =>
                  done.get *> second.background.use { waited =>
                    awaitLockWaiter(transactor).guarantee(release) *> held.flatMap(_.embedNever) *> waited.flatMap(_.embedNever)
                  }
                }
    } yield result

  private def awaitLockWaiter(transactor: Transactor, attemptsLeft: Int = 250): IO[Unit] =
    lockWaiters(transactor).flatMap {
      case n if n > 0            => IO.unit
      case _ if attemptsLeft > 0 => IO.sleep(20.millis) *> awaitLockWaiter(transactor, attemptsLeft - 1)
      case _                     => IO.raiseError(new IllegalStateException("nothing waited for a lock of the open transaction"))
    }

  private def lockWaiters(transactor: Transactor): IO[Int] =
    transactor.inSession {
      summon[Session[IO]].unique(
        sql"SELECT count(*)::int4 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()".query(int4)
      )
    }
}
