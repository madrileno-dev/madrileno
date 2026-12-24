#!/usr/bin/env -S scala-cli shebang

//> using scala 3.9.0
//> using jvm 21
//> using toolkit default
//> using dep com.lihaoyi::mainargs:0.7.8
//> using dep org.postgresql:postgresql:42.7.15
//> using file app
//> using file checkout
//> using mainClass AppMain

import app.*
import checkout.*
import mainargs.{arg, main, Flag, ParserForMethods}

import scala.concurrent.duration.*

object AppMain {
  private val root = os.pwd

  @main(doc = "Compile, apply pending migrations, start the app in the background and wait until it answers the health check.")
  def start(
    @arg(doc = "seconds to wait for the health check (default 60)") timeout: Int = 60,
    @arg(name = "no-compile", doc = "skip `sbt --client compile`; run whatever is compiled") noCompile: Flag,
    @arg(name = "no-migrate", doc = "skip `migrate` before starting") noMigrate: Flag
  ): Unit =
    finish(Launcher.start(system(requireEnv = true, timeout = timeout), compileFirst = !noCompile.value, migrateFirst = !noMigrate.value))

  @main(doc = "Stop the app this launcher started: SIGTERM, then SIGKILL after the grace period.")
  def stop(
    @arg(doc =
      "seconds to wait for a clean exit (default 50, above the default HTTP_SHUTDOWN_TIMEOUT plus 15; raise it with a longer drain)"
    ) grace: Int = 50
  ): Unit =
    finish(Launcher.stop(system(requireEnv = false, grace = grace)))

  @main(doc = "Stop, then start.")
  def restart(
    @arg(doc = "seconds to wait for the health check (default 60)") timeout: Int = 60,
    @arg(name = "no-compile", doc = "skip `sbt --client compile`") noCompile: Flag,
    @arg(name = "no-migrate", doc = "skip `migrate` before starting") noMigrate: Flag,
    @arg(doc = "seconds to wait for a clean exit (default 50)") grace: Int = 50
  ): Unit =
    finish(
      Launcher
        .restart(system(requireEnv = true, timeout = timeout, grace = grace), compileFirst = !noCompile.value, migrateFirst = !noMigrate.value)
    )

  @main(doc = "Apply pending database migrations: runs MigrateMain on the cached classpath with the app's .env.")
  def migrate(
    @arg(doc = "drop everything in this checkout's own dev database first, for a migration that was edited or renamed") reset: Flag,
    @arg(name = "no-compile", doc = "skip `sbt --client compile`") noCompile: Flag
  ): Unit =
    finish(Launcher.migrate(system(requireEnv = true), compileFirst = !noCompile.value, reset = reset.value))

  @main(doc = "Record that the database in .env belongs to this checkout, which `migrate --reset` requires.")
  def claim(@arg(name = "take-over", doc = "also when another checkout owns it") takeOver: Flag): Unit =
    finish(system(requireEnv = true).claim(takeOver.value).fold(Launcher.Result(1, _), Launcher.Result(0, _)))

  @main(doc = "Report whether the app is running. Exit 0 when it answers the health check.")
  def status(): Unit = finish(Launcher.status(system(requireEnv = false)))

  @main(doc = "Print the end of the app's log.")
  def logs(@arg(doc = "how many lines (default 50)") lines: Int = 50): Unit = {
    println(system(requireEnv = false).logTail(lines))
    sys.exit(0)
  }

  private def system(
    requireEnv: Boolean,
    timeout: Int = 60,
    grace: Int = 50
  ): RealSystem = {
    if (!os.isFile(root / "build.sbt")) fail("run this from the project root (no build.sbt here)")
    val here    = Checkout.at(root)
    val envFile = here.root / ".env"
    val env     =
      if (os.isFile(envFile)) DotEnv.parse(os.read(envFile))
      else if (requireEnv) fail(Checkout.missingEnv(here.linked))
      else Map.empty[String, String]
    if (requireEnv) Collisions.of(here, sys.env) match {
      case Verdict.Refuse(message) => fail(message)
      case Verdict.Warn(message)   => System.err.println(s"warning: $message")
      case Verdict.Fine            => ()
    }
    new RealSystem(here.root, env, Settings.of(here.root, sys.env), timeout.seconds, grace.seconds)
  }

  private def finish(result: Launcher.Result): Unit = {
    println(result.message)
    sys.exit(result.exitCode)
  }

  private def fail(message: String): Nothing = {
    System.err.println(s"error: $message")
    sys.exit(2)
  }

  def main(args: Array[String]): Unit =
    ParserForMethods(this).runEither(args.toIndexedSeq).left.foreach { usage =>
      System.err.println(usage)
      sys.exit(2)
    }
}
