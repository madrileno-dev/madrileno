package feature

import checkout.{Checkout, DotEnv, PortOwner, Settings}

object Setup {
  final case class Result(
    env: String,
    port: Int,
    database: String,
    notes: List[String])

  private val UrlWithPort = """(https?://(?:\[[^\]]+\]|[^:/\[]+)):\d+(.*)""".r

  def plan(
    checkout: Checkout,
    explicitName: Option[String],
    env: String,
    base: Settings,
    others: List[Settings],
    owner: Int => PortOwner,
    databaseTaken: String => Boolean,
    appRunning: Boolean
  ): Either[String, Result] = {
    val before  = DotEnv.parse(env)
    val current = Settings.from(before, Map.empty)
    for {
      baseName <- base.pgDatabase.toRight("no PG_DATABASE in .env or .env.sample")
      alreadySetUp = Ports.inRange(current.port) && current.pgDatabase.exists(_ != baseName)
      slug <- slugFor(checkout, explicitName, alreadySetUp)
      port <- portFor(checkout.root, current.port, others.map(_.port), owner, appRunning)
    } yield {
      def free(name: String) = !databaseTaken(name) && !others.exists(_.sameDatabase(current.copy(pgDatabase = Some(name))))
      val kept               = current.pgDatabase.filter(name => explicitName.isEmpty && name != baseName && free(name))
      val named              = Names.database(baseName, slug)
      val database           = kept.getOrElse(if (free(named)) named else Names.database(baseName, s"${slug}_${Names.hash(checkout.root.toString)}"))
      val (baseUrl, baseUrlNote) = before.get("BASE_URL").filter(_.nonEmpty) match {
        case Some(UrlWithPort(host, path)) => (s"$host:$port$path", None)
        case Some(url)                     => (url, Some(s"BASE_URL stays $url: it has no port to change"))
        case None                          => (s"http://localhost:$port", None)
      }
      val remoteNote = Option.when(!current.local)(s"PG_HOST is ${current.pgHost}: create the database $database there yourself")
      val leftNote   = current.pgDatabase
        .filter(name => name != baseName && name != database && free(name))
        .map(name => s"if database $name was created, it stays on the server until you drop it yourself")
      Result(
        env = EnvFile.set(
          env,
          List("PORT" -> port.toString, "BASE_URL" -> baseUrl, "PG_DATABASE" -> database).filterNot((key, value) => before.get(key).contains(value))
        ),
        port = port,
        database = database,
        notes = baseUrlNote.toList ++ remoteNote ++ leftNote
      )
    }
  }

  def nextCommand(changed: Boolean, appRunning: Boolean): String =
    if (changed && appRunning) "./scripts/app.scala restart" else "./scripts/app.scala start"

  private def slugFor(
    checkout: Checkout,
    explicitName: Option[String],
    alreadySetUp: Boolean
  ): Either[String, String] = {
    val pathHash = Names.hash(checkout.root.toString)
    if (explicitName.isEmpty && !checkout.linked && !alreadySetUp)
      Left("this is not a linked worktree: pass --name <name> to give it a port and a database of its own. The main checkout does not need them")
    else
      Right(
        explicitName
          .orElse(checkout.branch)
          .map(name => Some(Names.slug(name)).filter(_.nonEmpty).getOrElse(pathHash))
          .getOrElse(s"${Names.slug(checkout.root.last)}_$pathHash".stripPrefix("_"))
      )
  }

  private def portFor(
    root: os.Path,
    current: Int,
    used: List[Int],
    owner: Int => PortOwner,
    appRunning: Boolean
  ): Either[String, Int] = {
    val ours = owner(current) match {
      case PortOwner.Nobody         => true
      case PortOwner.Directory(dir) => dir == root
      case PortOwner.Unknown        => appRunning
    }
    if (Ports.inRange(current) && ours && !used.exists(port => Ports.blockOf(port) == Ports.blockOf(current))) Right(current)
    else Ports.block(root, used.toSet, owner).toRight(s"no ten free ports in a row between ${Ports.First} and ${Ports.Last}")
  }
}
