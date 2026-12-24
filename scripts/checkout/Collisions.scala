package checkout

enum Verdict {
  case Fine
  case Warn(message: String)
  case Refuse(message: String)
}

object Collisions {
  private val ComposeKeys =
    List("PG_PORT", "PG_USER", "PG_PASSWORD", "MAILER_PORT", "S3_ACCESS_KEY_ID", "S3_SECRET_ACCESS_KEY", "S3_BUCKET")

  def of(checkout: Checkout, inherited: Map[String, String]): Verdict =
    check(checkout, Settings.of(checkout.root, inherited), others(checkout))

  def others(checkout: Checkout): Map[os.Path, Settings] =
    checkout.others
      .filter(dir => checkout.main.contains(dir) || os.isFile(dir / ".env"))
      .map(dir => dir -> Settings.of(dir))
      .toMap

  def check(
    checkout: Checkout,
    mine: Settings,
    others: Map[os.Path, Settings]
  ): Verdict = {
    val where   = if (checkout.linked) "in the one whose .env was copied from the other" else "there"
    val clashes = others.toList.map((dir, settings) => dir -> shared(mine, settings)).filter(_._2.nonEmpty).sortBy(_._1)
    clashes.find((dir, _) => checkout.main.contains(dir)) match {
      case Some((main, what)) =>
        Verdict.Refuse(
          s"this worktree shares ${what.mkString(" and ")} with the main checkout in $main: " +
            "run `./scripts/feature.scala setup`, which gives it a port and a database of its own"
        )
      case None if clashes.nonEmpty =>
        Verdict.Warn(
          clashes
            .map((dir, what) =>
              s"the worktree in $dir shares ${what.mkString(" and ")} with this checkout: run `./scripts/feature.scala setup` $where"
            )
            .mkString("\n")
        )
      case None => Verdict.Fine
    }
  }

  def composeDifferences(mine: Map[String, String], main: Map[String, String]): List[String] =
    ComposeKeys.filter(key => mine.get(key) != main.get(key))

  private def shared(mine: Settings, other: Settings): List[String] =
    Option.when(mine.port == other.port)(s"port ${mine.port}").toList ++
      mine.pgDatabase.filter(_ => mine.sameDatabase(other)).map(name => s"database $name")
}
