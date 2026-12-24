package checkout

class SettingsSuite extends munit.FunSuite {
  test("a missing database name comes from the sample, a missing port does not") {
    val settings = Settings.from(env = Map.empty, sample = Map("PORT" -> "1", "PG_PORT" -> "2", "PG_DATABASE" -> "shop"))
    assertEquals(settings, Settings(port = 9000, "localhost", pgPort = 5432, Some("shop"), "postgres", ""))
  }

  test("the values in .env win over the inherited environment and the sample") {
    val dir = os.temp.dir()
    os.write(dir / ".env.sample", "PORT=9000\nPG_DATABASE=shop\n")
    os.write(dir / ".env", "PORT=20410\nPG_DATABASE=shop_inv\nPG_PORT=55432\n")
    val settings = Settings.of(dir, inherited = Map("PORT" -> "7", "PG_USER" -> "app"))
    assertEquals((settings.port, settings.pgDatabase, settings.pgPort, settings.pgUser), (20410, Some("shop_inv"), 55432, "app"))
  }

  test("without a .env the environment wins over the sample") {
    val dir = os.temp.dir()
    os.write(dir / ".env.sample", "PORT=9000\nPG_DATABASE=shop\n")
    assertEquals(Settings.of(dir, inherited = Map("PORT" -> "9100")).port, 9100)
  }

  test("without a .env the sample stands in for it") {
    val dir = os.temp.dir()
    os.write(dir / ".env.sample", "PORT=9001\nPG_DATABASE=shop\n")
    assertEquals(Settings.of(dir).port, 9001)
  }

  test("only this machine's names for itself are local") {
    val hosts = List("localhost", "127.0.0.1", "::1", "db.example.com", "10.0.0.5")
    assertEquals(hosts.filter(h => Settings.from(Map("PG_HOST" -> h), Map.empty).local), List("localhost", "127.0.0.1", "::1"))
  }

  test("the same database name on another server is not the same database") {
    val here = Settings.from(Map("PG_DATABASE" -> "shop", "PG_PORT" -> "55432"), Map.empty)
    assert(here.sameDatabase(here.copy(port = 1, pgUser = "other")))
    assert(!here.sameDatabase(here.copy(pgPort = 5432)))
    assert(!here.sameDatabase(here.copy(pgHost = "db.example.com")))
    assert(!here.copy(pgDatabase = None).sameDatabase(here.copy(pgDatabase = None)))
  }

  test("localhost and 127.0.0.1 are the same server") {
    val here = Settings.from(Map("PG_DATABASE" -> "shop"), Map.empty)
    assert(here.sameDatabase(here.copy(pgHost = "127.0.0.1")))
  }
}
