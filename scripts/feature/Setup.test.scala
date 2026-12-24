package feature

import checkout.{Checkout, DotEnv, PortOwner, Settings}

class SetupSuite extends munit.FunSuite {
  private val main    = os.root / "work" / "shop"
  private val inv     = os.root / "work" / "inv"
  private val linked  = Checkout(inv, linked = true, Some("feat/inv"), Some(main), List(main))
  private val clone   = Checkout(inv, linked = false, Some("main"), None, Nil)
  private val mainEnv = "PORT=9000\nBASE_URL=\"http://localhost:9000\"\nPG_HOST='localhost'\nPG_PORT=55432\nPG_DATABASE=shop\nJWT_SECRET='mine'\n"
  private val base    = Settings.from(DotEnv.parse(mainEnv), Map.empty)

  private def plan(
    checkout: Checkout = linked,
    name: Option[String] = None,
    env: String = mainEnv,
    others: List[Settings] = List(base),
    owner: Int => PortOwner = _ => PortOwner.Nobody,
    databaseTaken: String => Boolean = _ => false,
    appRunning: Boolean = false
  ): Either[String, Setup.Result] = Setup.plan(checkout, name, env, base, others, owner, databaseTaken, appRunning)

  private def planned(result: Either[String, Setup.Result]): Setup.Result = result.fold(reason => fail(reason), identity)

  private def other(port: Int, database: String): Settings = base.copy(port = port, pgDatabase = Some(database))

  test("a copied .env gets a port and a database of its own, and keeps the rest") {
    val result = planned(plan())
    val env    = DotEnv.parse(result.env)
    assert(result.port >= Ports.First && result.port <= Ports.Last, result.port)
    assertEquals(result.database, "shop_feat_inv")
    assertEquals(
      env,
      DotEnv.parse(mainEnv) ++ Map("PORT" -> result.port.toString, "BASE_URL" -> s"http://localhost:${result.port}", "PG_DATABASE" -> "shop_feat_inv")
    )
    assertEquals(result.notes, Nil)
  }

  test("a second run changes nothing, also while this checkout's app is running") {
    val first = planned(plan())
    assertEquals(planned(plan(env = first.env)).env, first.env)
    val running = planned(plan(env = first.env, owner = port => if (port == first.port) PortOwner.Directory(inv) else PortOwner.Nobody))
    assertEquals(running.env, first.env)
  }

  test("a port with an unknown owner is kept only while this checkout's app is running") {
    val first   = planned(plan())
    val unknown = (port: Int) => if (port == first.port) PortOwner.Unknown else PortOwner.Nobody
    assertNotEquals(planned(plan(env = first.env, owner = unknown)).port, first.port)
    assertEquals(planned(plan(env = first.env, owner = unknown, appRunning = true)).env, first.env)
  }

  test("a clone that was set up needs no --name the second time, the main checkout stays as it is") {
    val first = planned(plan(checkout = clone, name = Some("pay"), others = Nil))
    assertEquals(planned(plan(checkout = clone, env = first.env, others = Nil)).env, first.env)
    val ownDatabase = mainEnv.replace("PG_DATABASE=shop", "PG_DATABASE=mine")
    assert(plan(checkout = clone, env = ownDatabase, others = Nil).left.exists(_.contains("--name")))
  }

  test("a second run keeps the database after the branch was renamed") {
    val renamed = linked.copy(branch = Some("feat/other"))
    assertEquals(planned(plan(checkout = renamed, env = planned(plan()).env)).database, "shop_feat_inv")
  }

  test("a port another checkout uses or listens on is replaced") {
    val first = planned(plan())
    val used  = planned(plan(env = first.env, others = List(base, other(first.port, "shop_pay"))))
    assertNotEquals(used.port, first.port)
    val elsewhere = PortOwner.Directory(os.root / "work" / "pay")
    val taken     = planned(plan(env = first.env, owner = port => if (port == first.port) elsewhere else PortOwner.Nobody))
    assertNotEquals(taken.port, first.port)
  }

  test("two branches with the same slug get different databases") {
    val result = planned(plan(others = List(base, other(20000, "shop_feat_inv"))))
    assertNotEquals(result.database, "shop_feat_inv")
    assert(result.database.startsWith("shop_feat_inv_"), result.database)
  }

  test("a database that belongs to a checkout git does not list is not taken, on the first run or the second") {
    val taken = (name: String) => name == "shop_feat_inv"
    assert(planned(plan(databaseTaken = taken)).database.startsWith("shop_feat_inv_"))
    assert(planned(plan(env = planned(plan()).env, databaseTaken = taken)).database.startsWith("shop_feat_inv_"))
  }

  test("a checkout that is not a linked worktree needs --name") {
    assert(plan(checkout = clone).left.exists(_.contains("--name")), plan(checkout = clone))
    val result = planned(plan(checkout = clone, name = Some("Second Clone"), others = Nil))
    assertEquals(result.database, "shop_second_clone")
    assertNotEquals(result.port, 9000)
  }

  test("a name given on the command line wins over the branch and an earlier run") {
    val renamed = planned(plan(name = Some("pay"), env = planned(plan()).env))
    assertEquals(renamed.database, "shop_pay")
    assert(renamed.notes.exists(_.contains("if database shop_feat_inv was created, it stays")), renamed.notes)
  }

  test("without a branch the name is the directory plus a hash of the path") {
    val List(one, two) = List("a", "b").map { id =>
      planned(plan(checkout = linked.copy(root = os.root / "tmp" / id / "shop", branch = None))).database
    }
    assert(one.startsWith("shop_shop_") && two.startsWith("shop_shop_"), one)
    assertNotEquals(one, two)
  }

  test("a branch without a single latin letter or digit still gets a database of its own") {
    val result = planned(plan(checkout = linked.copy(branch = Some("功能"))))
    assertEquals(result.database, s"shop_${Names.hash(inv.toString)}")
  }

  test("a remote PG_HOST adds a note to create the database by hand") {
    val result = planned(plan(env = mainEnv.replace("'localhost'", "db.example.com")))
    assert(result.notes.exists(note => note.contains("db.example.com") && note.contains("shop_feat_inv")), result.notes)
  }

  test("a BASE_URL on a LAN address keeps its host, one without a port stays and is mentioned") {
    val lan = planned(plan(env = mainEnv.replace("http://localhost:9000", "http://192.168.1.5:9000/api")))
    assertEquals(DotEnv.parse(lan.env)("BASE_URL"), s"http://192.168.1.5:${lan.port}/api")
    val tunnel = planned(plan(env = mainEnv.replace("http://localhost:9000", "https://me.example.com")))
    assertEquals(DotEnv.parse(tunnel.env)("BASE_URL"), "https://me.example.com")
    assert(tunnel.notes.exists(_.contains("BASE_URL")), tunnel.notes)
  }

  test("a running app has to be restarted when its .env changed") {
    assertEquals(Setup.nextCommand(changed = true, appRunning = true), "./scripts/app.scala restart")
    assertEquals(Setup.nextCommand(changed = true, appRunning = false), "./scripts/app.scala start")
    assertEquals(Setup.nextCommand(changed = false, appRunning = true), "./scripts/app.scala start")
  }

  test("without a free block it says so") {
    assert(plan(owner = _ => PortOwner.Unknown).left.exists(_.contains("20000")), plan(owner = _ => PortOwner.Unknown))
  }
}
