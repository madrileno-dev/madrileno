package madrileno.utils.observability

import cats.effect.{IO, IOLocal}

trait LogFields {
  def current: IO[Map[String, String]]
  def scope[A](fields: Map[String, String])(fa: IO[A]): IO[A]
}

object LogFields {
  val none: LogFields = new LogFields {
    override def current: IO[Map[String, String]]                        = IO.pure(Map.empty)
    override def scope[A](fields: Map[String, String])(fa: IO[A]): IO[A] = fa
  }

  def create: IO[LogFields] = IOLocal(Map.empty[String, String]).map { local =>
    new LogFields {
      override def current: IO[Map[String, String]]                        = local.get
      override def scope[A](fields: Map[String, String])(fa: IO[A]): IO[A] = local.asLocal.scope(fa)(fields)
    }
  }
}
