package app

import checkout.PortOwner

object Launcher {
  final case class Result(exitCode: Int, message: String)

  trait System {
    def root: os.Path
    def port: Int
    def environment: String
    def portOwner(): PortOwner
    def prepareDatabase(): Either[String, List[String]]
    def resettable(): Either[String, Boolean]
    def clean(): Either[String, Int]
    def currentState(): AppState
    def compile(): Either[String, Unit]
    def spawn(): Either[String, Long]
    def awaitHealthy(pid: Long): Health.Outcome
    def stop(pid: Long): Processes.StopOutcome
    def forgetPid(): Unit
    def migrate(): Either[String, Int]
    def logTail(): String
    def url: String
  }

  private def notStartedHere(sys: System): Result = {
    val setup = "`./scripts/feature.scala setup`"
    Result(
      1,
      sys.portOwner() match {
        case PortOwner.Directory(dir) if dir == sys.root =>
          s"an app of this checkout is on port ${sys.port} but was not started by this launcher (a developer's `~reStart` loop?): " +
            "use it, or stop it yourself"
        case PortOwner.Directory(dir) =>
          s"port ${sys.port} belongs to an app in $dir, not to this checkout, so do not test against it. " +
            s"$setup gives this checkout a port and a database of its own"
        case _ =>
          s"an app is on port ${sys.port}, but it is not clear which checkout it belongs to, so do not assume it is this one. " +
            s"Stop it, or give this checkout a port of its own with $setup"
      }
    )
  }

  def start(
    sys: System,
    compileFirst: Boolean,
    migrateFirst: Boolean = true
  ): Result =
    sys.currentState() match {
      case AppState.Running(pid)  => Result(0, s"app already running (pid $pid) at ${sys.url}")
      case AppState.Starting(pid) => Result(1, s"app is still starting (pid $pid); `app status` to check, `app stop` to give up")
      case AppState.Foreign       => notStartedHere(sys)
      case AppState.Stale(_)      =>
        sys.forgetPid()
        launch(sys, compileFirst, migrateFirst)
      case AppState.Stopped => launch(sys, compileFirst, migrateFirst)
    }

  private def launch(
    sys: System,
    compileFirst: Boolean,
    migrateFirst: Boolean
  ): Result =
    if (sys.portOwner() != PortOwner.Nobody) notStartedHere(sys)
    else
      onPreparedDatabase(sys) {
        compiled(sys, compileFirst)
          .orElse(if (migrateFirst) migrated(sys, s". Last log lines:\n${sys.logTail()}") else None)
          .getOrElse(spawnAndAwait(sys))
      }

  def migrate(
    sys: System,
    compileFirst: Boolean,
    reset: Boolean
  ): Result = {
    def run(clean: Boolean): Result =
      onPreparedDatabase(sys) {
        compiled(sys, compileFirst)
          .orElse(if (clean) cleaned(sys) else None)
          .orElse(migrated(sys, ""))
          .getOrElse(Result(0, if (clean) "database reset, its schema is up to date" else "database schema is up to date"))
      }
    if (!reset) run(clean = false)
    else notResettable(sys).getOrElse(sys.resettable().fold(Result(1, _), owned => run(clean = owned)))
  }

  private def notResettable(sys: System): Option[Result] =
    sys.currentState() match {
      case AppState.Running(_) | AppState.Starting(_) => Some(Result(1, "the app is running: `./scripts/app.scala stop` first, then reset"))
      case _ if sys.portOwner() != PortOwner.Nobody   => Some(notStartedHere(sys))
      case _ if sys.environment != "dev"              => Some(Result(1, s"APP_ENVIRONMENT is ${sys.environment}: only a dev database can be reset"))
      case AppState.Foreign | AppState.Stale(_) | AppState.Stopped => None
    }

  private def onPreparedDatabase(sys: System)(next: => Result): Result =
    sys.prepareDatabase() match {
      case Left(reason) => Result(1, reason)
      case Right(notes) =>
        val result = next
        result.copy(message = (notes :+ result.message).mkString("\n"))
    }

  private def compiled(sys: System, compileFirst: Boolean): Option[Result] =
    if (compileFirst) sys.compile().left.toOption.map(output => Result(1, s"compile failed:\n$output")) else None

  private def cleaned(sys: System): Option[Result] = failure(sys.clean(), "the reset", "")

  private def migrated(sys: System, detail: => String): Option[Result] = failure(sys.migrate(), "migrations", detail)

  private def failure(
    outcome: Either[String, Int],
    what: String,
    detail: => String
  ): Option[Result] =
    outcome match {
      case Left(reason) => Some(Result(1, s"$what could not be run: $reason"))
      case Right(0)     => None
      case Right(code)  => Some(Result(1, s"$what failed (exit $code)$detail"))
    }

  private def spawnAndAwait(sys: System): Result =
    sys.spawn() match {
      case Left(reason) => Result(1, s"could not start the app: $reason")
      case Right(pid)   =>
        sys.awaitHealthy(pid) match {
          case Health.Ready => Result(0, s"app ready at ${sys.url} (pid $pid)")
          case Health.Died  =>
            sys.forgetPid()
            died(sys.logTail())
          case Health.TimedOut =>
            sys.stop(pid)
            sys.forgetPid()
            Result(
              1,
              s"app did not answer the health check in time and was stopped (raise --timeout if the machine is slow). Last log lines:\n${sys.logTail()}"
            )
        }
    }

  private def pendingMigrations(logTail: String): Boolean = logTail.contains("pending DB migration")

  private def died(logTail: String): Result = {
    val hint =
      if (pendingMigrations(logTail)) " The database has pending migrations: run `./scripts/app.scala migrate` first."
      else ""
    Result(1, s"app exited before it became healthy.$hint Last log lines:\n$logTail")
  }

  def stop(sys: System): Result =
    sys.currentState() match {
      case AppState.Running(pid)  => stopPid(sys, pid)
      case AppState.Starting(pid) => stopPid(sys, pid)
      case AppState.Stale(_)      =>
        sys.forgetPid()
        Result(0, "app not running (removed a stale pid file)")
      case AppState.Foreign => notStartedHere(sys)
      case AppState.Stopped => Result(0, "app not running")
    }

  private def stopPid(sys: System, pid: Long): Result = {
    val outcome = sys.stop(pid)
    sys.forgetPid()
    outcome match {
      case Processes.Stopped    => Result(0, s"app stopped (pid $pid)")
      case Processes.Killed     => Result(0, s"app did not exit within the grace period and was killed (pid $pid)")
      case Processes.NotRunning => Result(0, s"app was already gone (pid $pid)")
    }
  }

  def status(sys: System): Result =
    sys.currentState() match {
      case AppState.Running(pid)  => Result(0, s"app running (pid $pid) at ${sys.url}")
      case AppState.Starting(pid) => Result(1, s"app starting (pid $pid): not answering the health check yet")
      case AppState.Stale(_)      =>
        sys.forgetPid()
        Result(1, "app not running (removed a stale pid file)")
      case AppState.Foreign => notStartedHere(sys)
      case AppState.Stopped => Result(1, "app not running")
    }

  def restart(
    sys: System,
    compileFirst: Boolean,
    migrateFirst: Boolean = true
  ): Result = {
    val stopped = stop(sys)
    if (stopped.exitCode != 0) stopped else start(sys, compileFirst, migrateFirst)
  }
}
