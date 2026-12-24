package app

import checkout.{Checkout, PortOwner}

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

class LauncherSuite extends munit.FunSuite {
  class Fake(
    var state: AppState,
    compileResult: Either[String, Unit] = Right(()),
    spawnResult: Either[String, Long] = Right(100L),
    health: Health.Outcome = Health.Ready,
    stopResult: Processes.StopOutcome = Processes.Stopped,
    migrateResult: Either[String, Int] = Right(0),
    owner: PortOwner = PortOwner.Nobody,
    prepareResult: Either[String, List[String]] = Right(Nil),
    resettableResult: Either[String, Boolean] = Right(true),
    cleanResult: Either[String, Int] = Right(0),
    val environment: String = "dev",
    linked: Boolean = true)
      extends Launcher.System {
    val checkout                                = Checkout(os.root / "work" / "shop", linked, None, None, Nil)
    val port                                    = 9000
    def portOwner(): PortOwner                  = owner
    def prepareDatabase()                       = prepareResult
    def resettable()                            = resettableResult
    def clean(): Either[String, Int]            = { actions += "clean"; cleanResult }
    val actions                                 = ListBuffer.empty[String]
    def currentState(): AppState                = state
    def compile(): Either[String, Unit]         = { actions += "compile"; compileResult }
    def spawn(): Either[String, Long]           = { actions += "spawn"; spawnResult }
    def awaitHealthy(pid: Long): Health.Outcome = { actions += s"await $pid"; health }
    def migrate(): Either[String, Int]          = { actions += "migrate"; migrateResult }
    def stop(pid: Long): Processes.StopOutcome  = { actions += s"stop $pid"; state = AppState.Stopped; stopResult }
    def forgetPid(): Unit                       = { actions += "forget pid"; state = AppState.Stopped }
    def logTail(): String                       = "LOG TAIL"
    val url                                     = "http://localhost:9000/v1/health-check"
  }

  test("start on a running app does nothing and succeeds") {
    val sys = Fake(AppState.Running(5L))
    val r   = Launcher.start(sys, compileFirst = true)
    assertEquals(r.exitCode, 0)
    assert(r.message.contains("already running") && r.message.contains("5"), r.message)
    assertEquals(sys.actions.toList, Nil)
  }

  private val own       = PortOwner.Directory(os.root / "work" / "shop")
  private val elsewhere = PortOwner.Directory(os.root / "work" / "other")

  test("start on an app of this checkout that it did not start says to use it") {
    val sys = Fake(AppState.Foreign, owner = own)
    val r   = Launcher.start(sys, compileFirst = true)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("not started by this launcher") && r.message.contains("use it, or stop it yourself"), r.message)
    assertEquals(sys.actions.toList, Nil)
  }

  test("start on another checkout's app names it, points to setup and does not recommend the app") {
    val r = Launcher.start(Fake(AppState.Foreign, owner = elsewhere), compileFirst = true)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("/work/other") && r.message.contains("./scripts/feature.scala setup"), r.message)
    assert(!r.message.contains("use it"), r.message)
  }

  test("in the main checkout, another checkout's app does not make the main one move") {
    val r = Launcher.start(Fake(AppState.Foreign, owner = elsewhere, linked = false), compileFirst = true)
    assert(r.message.contains("/work/other") && r.message.contains("not your main checkout"), r.message)
    assert(!r.message.contains("gives this checkout"), r.message)
  }

  test("start on an app nobody can place recommends neither using nor stopping it") {
    List(true -> "./scripts/feature.scala setup", false -> "PORT in .env").foreach { (linked, advice) =>
      val r = Launcher.start(Fake(AppState.Foreign, owner = PortOwner.Unknown, linked = linked), compileFirst = true)
      assertEquals(r.exitCode, 1)
      assert(r.message.contains("not clear which checkout") && r.message.contains(advice), r.message)
      assert(!r.message.contains("use it") && !r.message.toLowerCase.contains("stop it"), r.message)
    }
  }

  test("an app in a worktree inside this checkout is another checkout's") {
    val nested = os.root / "work" / "shop" / ".claude" / "worktrees" / "x"
    val r      = Launcher.start(Fake(AppState.Foreign, owner = PortOwner.Directory(nested)), compileFirst = true)
    assert(r.message.contains(nested.toString) && !r.message.contains("use it"), r.message)
  }

  test("a port taken by something that is not healthy stops the start before the compile") {
    List(AppState.Stopped, AppState.Stale(3L)).foreach { state =>
      val sys = Fake(state, owner = elsewhere)
      val r   = Launcher.start(sys, compileFirst = true)
      assertEquals(r.exitCode, 1)
      assert(r.message.contains("/work/other"), r.message)
      assert(!sys.actions.contains("compile"), sys.actions)
    }
  }

  test("start refuses before the compile when the database belongs to another checkout") {
    val sys = Fake(AppState.Stopped, prepareResult = Left("database shop belongs to the checkout in /work/other"))
    val r   = Launcher.start(sys, compileFirst = true)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("/work/other"), r.message)
    assertEquals(sys.actions.toList, Nil)
  }

  test("start says what was done to the database, also when it fails later") {
    val notes = Right(List("created database shop_inv"))
    val ok    = Launcher.start(Fake(AppState.Stopped, prepareResult = notes), compileFirst = true)
    assert(ok.message.startsWith("created database shop_inv\n") && ok.message.contains("app ready"), ok.message)
    val failed = Launcher.start(Fake(AppState.Stopped, prepareResult = notes, compileResult = Left("boom")), compileFirst = true)
    assert(failed.message.contains("created database shop_inv") && failed.message.contains("boom"), failed.message)
  }

  test("migrate prepares the database, compiles and migrates, with an app running or not") {
    List(AppState.Stopped, AppState.Running(5L)).foreach { state =>
      val sys = Fake(state, prepareResult = Right(List("created database shop_inv")))
      val r   = Launcher.migrate(sys, compileFirst = true, reset = false)
      assertEquals(r.exitCode, 0)
      assertEquals(sys.actions.toList, List("compile", "migrate"))
      assert(r.message.contains("created database shop_inv") && r.message.contains("up to date"), r.message)
    }
  }

  test("migrate reports a refused database, a failed compile and failed migrations") {
    val refused = Fake(AppState.Stopped, prepareResult = Left("not yours"))
    assertEquals(Launcher.migrate(refused, compileFirst = true, reset = false), Launcher.Result(1, "not yours"))
    assertEquals(refused.actions.toList, Nil)
    val uncompiled = Fake(AppState.Stopped, compileResult = Left("Foo.scala:3"))
    assert(Launcher.migrate(uncompiled, compileFirst = true, reset = false).message.contains("Foo.scala:3"))
    assertEquals(uncompiled.actions.toList, List("compile"))
    assertEquals(Launcher.migrate(Fake(AppState.Stopped, migrateResult = Right(1)), compileFirst = false, reset = false).exitCode, 1)
  }

  test("migrate --reset cleans, then migrates") {
    val sys = Fake(AppState.Stopped)
    assertEquals(Launcher.migrate(sys, compileFirst = true, reset = true).exitCode, 0)
    assertEquals(sys.actions.toList, List("compile", "clean", "migrate"))
  }

  test("migrate --reset on a missing database creates and migrates it") {
    val sys = Fake(AppState.Stopped, resettableResult = Right(false), prepareResult = Right(List("created database shop_inv")))
    val r   = Launcher.migrate(sys, compileFirst = true, reset = true)
    assertEquals(sys.actions.toList, List("compile", "migrate"))
    assert(r.message.contains("created database shop_inv"), r.message)
  }

  test("migrate --reset refuses a database that was not owned before") {
    val sys = Fake(AppState.Stopped, resettableResult = Left("run claim first"))
    assertEquals(Launcher.migrate(sys, compileFirst = true, reset = true), Launcher.Result(1, "run claim first"))
    assertEquals(sys.actions.toList, Nil)
  }

  test("migrate --reset refuses while an app is on the port") {
    val running = List(
      Fake(AppState.Running(5L), owner = own),
      Fake(AppState.Starting(5L)),
      Fake(AppState.Foreign, owner = own),
      Fake(AppState.Stopped, owner = own)
    )
    running.foreach { sys =>
      val r = Launcher.migrate(sys, compileFirst = true, reset = true)
      assertEquals(r.exitCode, 1)
      assert(r.message.contains("stop"), r.message)
      assertEquals(sys.actions.toList, Nil)
    }
  }

  test("migrate --reset refuses outside dev") {
    val sys = Fake(AppState.Stopped, environment = "staging")
    val r   = Launcher.migrate(sys, compileFirst = true, reset = true)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("staging"), r.message)
    assertEquals(sys.actions.toList, Nil)
  }

  test("a failed clean stops there") {
    List(Right(1), Left("no MigrateMain")).foreach { result =>
      val sys = Fake(AppState.Stopped, cleanResult = result)
      assertEquals(Launcher.migrate(sys, compileFirst = false, reset = true).exitCode, 1)
      assertEquals(sys.actions.toList, List("clean"))
    }
  }

  test("start compiles, migrates, spawns, waits, and reports the url and pid") {
    val sys = Fake(AppState.Stopped)
    val r   = Launcher.start(sys, compileFirst = true)
    assertEquals(r.exitCode, 0)
    assertEquals(sys.actions.toList, List("compile", "migrate", "spawn", "await 100"))
    assert(r.message.contains(sys.url) && r.message.contains("100"), r.message)
  }

  test("start can skip the compile") {
    val sys = Fake(AppState.Stopped)
    Launcher.start(sys, compileFirst = false)
    assertEquals(sys.actions.toList, List("migrate", "spawn", "await 100"))
  }

  test("a stale pid file is forgotten before starting") {
    val sys = Fake(AppState.Stale(3L))
    val r   = Launcher.start(sys, compileFirst = false)
    assertEquals(r.exitCode, 0)
    assertEquals(sys.actions.toList, List("forget pid", "migrate", "spawn", "await 100"))
  }

  test("a failed compile stops there and passes the compiler's message through") {
    val sys = Fake(AppState.Stopped, compileResult = Left("[error] Foo.scala:3: not found"))
    val r   = Launcher.start(sys, compileFirst = true)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("Foo.scala:3"), r.message)
    assertEquals(sys.actions.toList, List("compile"))
  }

  test("an app that dies before it is healthy fails with the log tail, and its pid is forgotten") {
    val sys = Fake(AppState.Stopped, health = Health.Died)
    val r   = Launcher.start(sys, compileFirst = false)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("LOG TAIL"), r.message)
    assertEquals(sys.actions.toList, List("migrate", "spawn", "await 100", "forget pid"))
  }

  private val pendingTail = "WARN Migrations$ - 6 pending DB migration(s): 1 - user auth\nERROR Application stopped"

  test("a failed migration stops the start before the app is spawned") {
    val sys = Fake(AppState.Stopped, migrateResult = Right(1))
    val r   = Launcher.start(sys, compileFirst = false)
    assertEquals(r.exitCode, 1)
    assertEquals(sys.actions.toList, List("migrate"))
    assert(r.message.contains("migrations failed (exit 1)") && r.message.contains("LOG TAIL"), r.message)
  }

  test("migrations that cannot run stop the start with the reason") {
    val sys = Fake(AppState.Stopped, migrateResult = Left("no MigrateMain among the compiled classes"))
    val r   = Launcher.start(sys, compileFirst = false)
    assertEquals(r.exitCode, 1)
    assertEquals(sys.actions.toList, List("migrate"))
    assert(r.message.contains("no MigrateMain"), r.message)
  }

  test("start can skip the migrations") {
    val sys = Fake(AppState.Stopped)
    Launcher.start(sys, compileFirst = false, migrateFirst = false)
    assertEquals(sys.actions.toList, List("spawn", "await 100"))
  }

  test("with --no-migrate, an app that died over pending migrations gets a hint to run them") {
    val sys = new Fake(AppState.Stopped, health = Health.Died) {
      override def logTail(): String = pendingTail
    }
    val r = Launcher.start(sys, compileFirst = false, migrateFirst = false)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("app.scala migrate"), r.message)
    assertEquals(sys.actions.toList, List("spawn", "await 100", "forget pid"))
  }

  test("an app that is still not healthy at the deadline is stopped, so no half-started process is left behind") {
    val sys = Fake(AppState.Stopped, health = Health.TimedOut)
    val r   = Launcher.start(sys, compileFirst = false)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("--timeout") && r.message.contains("LOG TAIL"), r.message)
    assertEquals(sys.actions.toList, List("migrate", "spawn", "await 100", "stop 100", "forget pid"))
  }

  test("stop on a running app stops it and forgets the pid") {
    val sys = Fake(AppState.Running(5L))
    val r   = Launcher.stop(sys)
    assertEquals(r.exitCode, 0)
    assertEquals(sys.actions.toList, List("stop 5", "forget pid"))
  }

  test("stop says so when it had to kill") {
    val sys = Fake(AppState.Starting(5L), stopResult = Processes.Killed)
    val r   = Launcher.stop(sys)
    assertEquals(r.exitCode, 0)
    assert(r.message.contains("killed"), r.message)
  }

  test("stop on a stopped app is a no-op that succeeds; a stale pid is cleaned up") {
    assertEquals(Launcher.stop(Fake(AppState.Stopped)).exitCode, 0)
    val stale = Fake(AppState.Stale(3L))
    assertEquals(Launcher.stop(stale).exitCode, 0)
    assertEquals(stale.actions.toList, List("forget pid"))
  }

  test("stop leaves a foreign app alone and says so") {
    val sys = Fake(AppState.Foreign, owner = elsewhere)
    val r   = Launcher.stop(sys)
    assertEquals(r.exitCode, 1)
    assert(r.message.contains("/work/other"), r.message)
    assertEquals(sys.actions.toList, Nil)
  }

  test("status exits 0 only for a running app and always says which state it found") {
    assertEquals(Launcher.status(Fake(AppState.Running(5L))).exitCode, 0)
    assertEquals(Launcher.status(Fake(AppState.Starting(5L))).exitCode, 1)
    assertEquals(Launcher.status(Fake(AppState.Stopped)).exitCode, 1)
    assertEquals(Launcher.status(Fake(AppState.Foreign)).exitCode, 1)
    assert(Launcher.status(Fake(AppState.Starting(5L))).message.contains("starting"))
    assert(Launcher.status(Fake(AppState.Stopped)).message.contains("not running"))
  }

  test("status on a stale pid file cleans it up and reports not running") {
    val sys = Fake(AppState.Stale(3L))
    val r   = Launcher.status(sys)
    assertEquals(r.exitCode, 1)
    assertEquals(sys.actions.toList, List("forget pid"))
  }

  test("restart stops a running app and starts again") {
    val sys = Fake(AppState.Running(5L))
    val r   = Launcher.restart(sys, compileFirst = true)
    assertEquals(r.exitCode, 0)
    assertEquals(sys.actions.toList, List("stop 5", "forget pid", "compile", "migrate", "spawn", "await 100"))
  }

  test("restart of a stopped app is just a start") {
    val sys = Fake(AppState.Stopped)
    Launcher.restart(sys, compileFirst = false)
    assertEquals(sys.actions.toList, List("migrate", "spawn", "await 100"))
  }
}
