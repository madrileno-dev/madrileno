package checkout

class CollisionsSuite extends munit.FunSuite {
  private val main     = os.root / "work" / "shop"
  private val inv      = os.root / "work" / "inv"
  private val pay      = os.root / "work" / "pay"
  private val mainOnes = Settings(9000, "localhost", 55432, Some("shop"), "postgres", "postgres")
  private val invOnes  = mainOnes.copy(port = 20410, pgDatabase = Some("shop_inv"))
  private val linked   = Checkout(inv, linked = true, Some("inv"), Some(main), List(main, pay))
  private val primary  = Checkout(main, linked = false, Some("main"), None, List(inv, pay))

  private def refusal(verdict: Verdict): String = verdict match {
    case Verdict.Refuse(message) => message
    case other                   => fail(s"expected a refusal, got $other")
  }

  private def warning(verdict: Verdict): String = verdict match {
    case Verdict.Warn(message) => message
    case other                 => fail(s"expected a warning, got $other")
  }

  test("a linked worktree with the main checkout's port and database is refused") {
    val message = refusal(Collisions.check(linked, mainOnes, Map(main -> mainOnes)))
    List("port 9000", "database shop", main.toString, "./scripts/feature.scala setup").foreach(part => assert(message.contains(part), message))
  }

  test("sharing only one of the two is refused too, and only that one is named") {
    val port = refusal(Collisions.check(linked, invOnes.copy(port = 9000), Map(main -> mainOnes)))
    assert(port.contains("port 9000") && !port.contains("database shop"), port)
    val database = refusal(Collisions.check(linked, invOnes.copy(pgDatabase = Some("shop")), Map(main -> mainOnes)))
    assert(database.contains("database shop") && !database.contains("port 9000"), database)
  }

  test("the main checkout only warns about a worktree that copied its .env") {
    val message = warning(Collisions.check(primary, mainOnes, Map(inv -> mainOnes, pay -> invOnes)))
    assert(message.contains(inv.toString) && !message.contains(pay.toString), message)
    assert(message.endsWith("setup` there"), message)
  }

  test("two linked worktrees with the same port only warn") {
    val message = warning(Collisions.check(linked, invOnes, Map(main -> mainOnes, pay -> invOnes.copy(pgDatabase = Some("shop_pay")))))
    assert(message.contains(pay.toString) && message.contains("port 20410"), message)
    assert(message.contains("in the one whose .env was copied") && !message.contains("there"), message)
  }

  test("different port and database is Fine") {
    assertEquals(Collisions.check(linked, invOnes, Map(main -> mainOnes)), Verdict.Fine)
  }

  test("of reads the main checkout's settings even without a .env, and other worktrees only with one") {
    val root                 = os.temp.dir()
    val List(shop, mine, wt) = List("shop", "mine", "wt").map(root / _)
    List(shop, mine, wt).foreach(d => os.write(d / ".env.sample", "PORT=9000\nPG_DATABASE=shop\n", createFolders = true))
    os.write(mine / ".env", "PORT=9000\nPG_DATABASE=shop_mine\n")
    val message = refusal(Collisions.of(Checkout(mine, linked = true, None, Some(shop), List(shop, wt)), Map.empty))
    assert(message.contains(shop.toString) && !message.contains(wt.toString), message)
    assertEquals(Collisions.of(Checkout(shop, linked = false, None, None, List(wt)), Map.empty), Verdict.Fine)
  }

  test("compose differences name the keys, not the values, and only the ones compose reads") {
    val mine = Map("PG_PORT" -> "1", "PG_PASSWORD" -> "a", "S3_BUCKET" -> "b", "PORT" -> "1")
    val them = Map("PG_PORT" -> "2", "PG_PASSWORD" -> "b", "S3_BUCKET" -> "b", "PORT" -> "2")
    assertEquals(Collisions.composeDifferences(mine, them), List("PG_PORT", "PG_PASSWORD"))
  }
}
