package madrileno.utils.observability

import cats.effect.{IO, Ref}
import cats.syntax.all.*

final class OutageLog {
  private val lastFailure: Ref[IO, Option[Class[?]]] = Ref.unsafe(None)

  def failed(error: Throwable)(log: IO[Unit]): IO[Unit] =
    lastFailure.getAndSet(Some(error.getClass)).flatMap(previous => log.unlessA(previous.contains(error.getClass)))

  def recovered(log: IO[Unit]): IO[Unit] =
    lastFailure.getAndSet(None).flatMap(previous => log.whenA(previous.isDefined))
}
