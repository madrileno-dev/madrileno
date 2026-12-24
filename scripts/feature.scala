#!/usr/bin/env -S scala-cli shebang

//> using scala 3.9.0
//> using jvm 21
//> using toolkit default
//> using dep com.lihaoyi::mainargs:0.7.8
//> using dep org.postgresql:postgresql:42.7.15
//> using file app/Processes.scala
//> using file checkout
//> using file feature
//> using mainClass FeatureMain

import app.{PidFile, Processes}
import checkout.*
import feature.*
import mainargs.{arg, main, Leftover, ParserForMethods}

object FeatureMain {
  private val root = os.pwd

  @main(doc = "Give this checkout a port and a database of its own: write them to its .env, copied from the main checkout's when there is none.")
  def setup(
    @arg(doc = "what to name the database after (default: the branch); outside a linked worktree, required the first time") name: Option[String] =
      None
  ): Unit = {
    val here   = checkoutHere()
    val sample = here.root / ".env.sample"
    val target = here.root / ".env"
    val source = (target :: here.main.map(_ / ".env").toList ::: List(sample))
      .find(os.isFile(_))
      .getOrElse(fail("no .env and no .env.sample to start from"))
    val text     = os.read(source)
    val defaults = if (os.isFile(sample)) DotEnv.parse(os.read(sample)) else Map.empty
    val base     = here.main.fold(Settings.from(defaults, defaults))(Settings.of(_))
    val server   = Settings.from(DotEnv.parse(text), defaults)
    val running  = PidFile.read(here.root / "target" / "app" / "app.pid").exists(Processes.alive)
    Setup.plan(here, name, text, base, Collisions.others(here).values.toList, PortOwner.of(_), ownedElsewhere(here, server), running) match {
      case Left(reason)  => finish(1, s"error: $reason")
      case Right(result) =>
        val changed = source != target || result.env != text
        if (changed) EnvFile.write(target, result.env, from = source)
        val header = if (!changed) ".env is set up already" else if (source == target) "changed .env" else s"wrote .env (from $source)"
        val sbt    = Option.when(changed && os.exists(here.root / "project" / "target" / "active.json"))(
          "an sbt server is running here with the old .env: `sbt --client shutdown` before you use `~reStart`"
        )
        finish(
          0,
          (List(header, s"  app       http://localhost:${result.port}", s"  database  ${result.database}") ++
            result.notes.map(note => s"note: $note") ++ sbt.map(note => s"note: $note") :+ s"next: ${Setup.nextCommand(changed, running)}")
            .mkString("\n")
        )
    }
  }

  @main(doc = "List the databases whose checkout is gone, or drop the ones named.")
  def prune(@arg(doc = "databases to drop, from the list that prune prints without any") databases: Leftover[String]): Unit = {
    databases.value.find(_.startsWith("-")).foreach(option => fail(s"unknown option $option: prune takes only the names of databases"))
    val here     = checkoutHere()
    val settings = Settings.of(here.root, sys.env)
    if (!settings.local) finish(1, s"error: PG_HOST is ${settings.pgHost}: prune only works on a database server on this machine")
    val inUse = (settings :: Collisions.others(here).values.toList).flatMap(_.pgDatabase).toSet
    Prune
      .run(new JdbcDatabaseServer(settings), databases.value, Checkout.existsAt, inUse)
      .fold(reason => finish(1, s"error: $reason"), lines => finish(0, lines.mkString("\n")))
  }

  private def ownedElsewhere(here: Checkout, server: Settings)(database: String): Boolean =
    new DevDatabase(server.copy(pgDatabase = Some(database)), new JdbcDatabaseServer(server), here, Checkout.existsAt).owner() match {
      case Right(Some(Owner.Other(_))) => true
      case _                           => false
    }

  private def checkoutHere(): Checkout = {
    if (!os.isFile(root / "build.sbt")) fail("run this from the project root (no build.sbt here)")
    Checkout.at(root)
  }

  private def finish(exitCode: Int, message: String): Nothing = {
    (if (exitCode == 0) System.out else System.err).println(message)
    sys.exit(exitCode)
  }

  private def fail(message: String): Nothing = finish(2, s"error: $message")

  def main(args: Array[String]): Unit =
    ParserForMethods(this).runEither(args.toIndexedSeq).left.foreach { usage =>
      System.err.println(usage)
      sys.exit(2)
    }
}
