package madrileno.utils.observability

import cats.effect.{IO, Ref}
import cats.syntax.all.*

import scala.concurrent.duration.*

final class OutageLog {
  import OutageLog.*

  private val lastLogged: Ref[IO, Option[Logged]] = Ref.unsafe(None)

  def failed(error: Throwable)(log: IO[Unit]): IO[Unit] =
    IO.monotonic.flatMap { now =>
      val current = Logged(error.getClass, Option(error.getMessage), now)
      lastLogged.modify {
        case Some(last) if last.isSameKind(current) && now - last.at < remindAfter => (Some(last), IO.unit)
        case _                                                                     => (Some(current), log)
      }.flatten
    }

  def recovered(log: IO[Unit]): IO[Unit] =
    lastLogged.getAndSet(None).flatMap(last => log.whenA(last.isDefined))
}

object OutageLog {
  private val remindAfter = 5.minutes

  private final case class Logged(
    error: Class[?],
    message: Option[String],
    at: FiniteDuration) {
    def isSameKind(other: Logged): Boolean = error == other.error && message == other.message
  }
}
