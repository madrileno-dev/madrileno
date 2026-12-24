package checkout

final class DevDatabase(
  settings: Settings,
  server: DatabaseServer,
  me: os.Path,
  exists: os.Path => Boolean) {

  def owner(): Either[String, Option[Owner]] =
    managed.fold(_ => Right(None), find)

  def prepare(): Either[String, List[String]] =
    managed.fold(
      _ => Right(Nil),
      name =>
        find(name).flatMap {
          case None                   => create(name)
          case Some(Owner.Other(dir)) =>
            Left(s"database $name belongs to the checkout in $dir: run `./scripts/feature.scala setup`, which gives this checkout one of its own")
          case Some(_) => Right(Nil)
        }
    )

  def resettable(): Either[String, Boolean] =
    managed.flatMap { name =>
      val claim = "if only this checkout uses it, run `./scripts/app.scala claim` first"
      find(name).flatMap {
        case None                      => Right(false)
        case Some(Owner.Mine)          => Right(true)
        case Some(Owner.Other(dir))    => Left(s"database $name belongs to the checkout in $dir, so it is not reset")
        case Some(Owner.Gone(dir))     => Left(s"database $name belonged to the checkout in $dir, which is gone: $claim")
        case Some(Owner.Foreign(text)) => Left(s"database $name has no owner on record, only the comment \"$text\": $claim")
        case Some(Owner.Nobody)        => Left(s"database $name has no owner on record: $claim")
      }
    }

  def claim(takeOver: Boolean): Either[String, String] =
    managed.flatMap { name =>
      def take(before: String): Either[String, String] =
        server
          .comment(name, Ownership.text(me))
          .left
          .map(reason => s"could not record the owner of database $name: $reason")
          .map(_ => s"database $name now belongs to this checkout$before")
      find(name).flatMap {
        case None                               => Left(s"database $name does not exist: `./scripts/app.scala start` creates it for this checkout")
        case Some(Owner.Mine)                   => Right(s"database $name already belongs to this checkout")
        case Some(Owner.Nobody)                 => take("")
        case Some(Owner.Gone(dir))              => take(s". Before, it belonged to the one in $dir")
        case Some(Owner.Foreign(text))          => take(s". Its comment was \"$text\"")
        case Some(Owner.Other(dir)) if takeOver => take(s". Before, it belonged to the one in $dir")
        case Some(Owner.Other(dir))             =>
          Left(s"database $name belongs to the checkout in $dir. To take it over all the same: `./scripts/app.scala claim --take-over`")
      }
    }

  private val managed: Either[String, String] =
    if (!settings.local) Left(s"PG_HOST is ${settings.pgHost}: only a database on this machine can be claimed or reset")
    else settings.pgDatabase.toRight("no PG_DATABASE in .env")

  private def find(name: String): Either[String, Option[Owner]] =
    server.state(name).map {
      case DatabaseState.Missing          => None
      case DatabaseState.Present(comment) => Some(Ownership.of(comment, me, exists))
    }

  private def create(name: String): Either[String, List[String]] =
    server.create(name) match {
      case Left(reason) =>
        val sql = s"CREATE DATABASE ${DatabaseServer.identifier(name)} OWNER ${DatabaseServer.identifier(settings.pgUser)}"
        Left(s"could not create database $name: $reason. As an administrator: $sql")
      case Right(()) =>
        val unmarked = server.comment(name, Ownership.text(me)).left.toOption
        Right(s"created database $name" :: unmarked.map(reason => s"warning: could not record its owner: $reason").toList)
    }
}
