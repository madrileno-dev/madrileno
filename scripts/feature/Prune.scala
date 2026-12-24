package feature

import checkout.{Checkout, DatabaseServer, Ownership}

object Prune {
  def gone(
    commented: List[(String, String)],
    exists: os.Path => Boolean,
    inUse: Set[String]
  ): List[(String, os.Path)] =
    for {
      (database, comment) <- commented
      dir                 <- Ownership.checkoutIn(comment).toList
      if !exists(dir) && !inUse(database)
    } yield database -> dir

  def run(
    server: DatabaseServer,
    names: Seq[String],
    inUse: Set[String],
    exists: os.Path => Boolean = Checkout.existsAt
  ): Either[String, List[String]] =
    server.commented().map(gone(_, exists, inUse)).flatMap { candidates =>
      names.filterNot(candidates.map(_._1).contains) match {
        case Nil if names.isEmpty => Right(listing(candidates))
        case Nil                  =>
          val outcomes = names.toList.distinct.map(name => server.drop(name).map(_ => s"dropped $name"))
          val lines    = outcomes.map(_.merge)
          if (outcomes.exists(_.isLeft)) Left(lines.mkString("\n")) else Right(lines)
        case unknown => Left(s"not the database of a missing checkout: ${unknown.mkString(", ")}; nothing was dropped")
      }
    }

  private def listing(candidates: List[(String, os.Path)]): List[String] =
    if (candidates.isEmpty) List("no database of a missing checkout")
    else {
      val width = candidates.map(_._1.length).max
      candidates.map((database, dir) => s"${database.padTo(width, ' ')}  $dir") :+
        "drop one with `./scripts/feature.scala prune <database>`; if its checkout was only moved, run `./scripts/app.scala claim` there instead"
    }
}
