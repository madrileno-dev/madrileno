package checkout

final case class Settings(
  port: Int,
  pgHost: String,
  pgPort: Int,
  pgDatabase: Option[String],
  pgUser: String,
  pgPassword: String) {
  def local: Boolean = Settings.LocalHosts(pgHost)

  def sameDatabase(other: Settings): Boolean =
    pgDatabase.isDefined && pgDatabase == other.pgDatabase && pgPort == other.pgPort && (pgHost == other.pgHost || (local && other.local))
}

object Settings {
  private val LocalHosts = Set("localhost", "127.0.0.1", "::1")

  def from(env: Map[String, String], sample: Map[String, String]): Settings =
    Settings(
      port = env.get("PORT").flatMap(_.toIntOption).getOrElse(9000),
      pgHost = env.getOrElse("PG_HOST", "localhost"),
      pgPort = env.get("PG_PORT").flatMap(_.toIntOption).getOrElse(5432),
      pgDatabase = env.get("PG_DATABASE").orElse(sample.get("PG_DATABASE")),
      pgUser = env.getOrElse("PG_USER", "postgres"),
      pgPassword = env.getOrElse("PG_PASSWORD", "")
    )

  def of(dir: os.Path, inherited: Map[String, String] = Map.empty): Settings = {
    val sample = read(dir / ".env.sample").getOrElse(Map.empty)
    from(read(dir / ".env").fold(sample ++ inherited)(inherited ++ _), sample)
  }

  private def read(file: os.Path): Option[Map[String, String]] = Option.when(os.isFile(file))(DotEnv.parse(os.read(file)))
}
