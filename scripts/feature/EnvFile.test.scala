package feature

import checkout.Checkout

class EnvFileSuite extends munit.FunSuite {
  test("set replaces the value and leaves every other byte alone") {
    val text = "# PORT=9000\r\nexport PORT='9000'\r\nJWT_SECRET='s#1'\r\n"
    assertEquals(EnvFile.set(text, Seq("PORT" -> "20410")), "# PORT=9000\r\nexport PORT=20410\r\nJWT_SECRET='s#1'\r\n")
  }

  test("set keeps a comment behind the value, and does not touch a key that only ends the same") {
    assertEquals(EnvFile.set("PORT=9000 # the API\nPG_PORT=55432\n", Seq("PORT" -> "20410")), "PORT=20410 # the API\nPG_PORT=55432\n")
  }

  test("set changes every assignment of a key that occurs twice, and fills an empty one") {
    assertEquals(EnvFile.set("PORT=1\nPORT=\n", Seq("PORT" -> "2")), "PORT=2\nPORT=2\n")
  }

  test("setup starts from this checkout's .env, then the main one's, then the sample") {
    val dir  = os.temp.dir()
    val here = Checkout(dir / "inv", linked = true, None, Some(dir / "shop"), List(dir / "shop"))
    assertEquals(EnvFile.source(here), None)
    List(here.root / ".env.sample", dir / "shop" / ".env", here.root / ".env").foreach { file =>
      os.write(file, "", createFolders = true)
      assertEquals(EnvFile.source(here), Some(file))
    }
  }

  test("write copies the permissions of the file it came from, and keeps them on a second run") {
    val dir    = os.temp.dir()
    val source = dir / "main.env"
    os.write(source, "A=1\n", perms = "rw-------")
    EnvFile.write(dir / ".env", "A=2\n", from = source)
    EnvFile.write(dir / ".env", "A=3\n", from = dir / ".env")
    assertEquals(os.read(dir / ".env"), "A=3\n")
    assertEquals(os.perms(dir / ".env").toString, "rw-------")
    assertEquals(os.read(source), "A=1\n")
  }

  test("write replaces a link by a file, so the .env it points at stays as it was") {
    val dir    = os.temp.dir()
    val source = dir / "main.env"
    os.write(source, "A=1\n", perms = "rw-------")
    os.symlink(dir / ".env", source)
    EnvFile.write(dir / ".env", "A=2\n", from = dir / ".env")
    assertEquals(os.read(source), "A=1\n")
    assertEquals(os.read(dir / ".env"), "A=2\n")
    assertEquals(os.perms(dir / ".env").toString, "rw-------")
  }

  test("set appends a missing key, also when the last line has no line break") {
    assertEquals(EnvFile.set("A=1", Seq("PORT" -> "2", "B" -> "3")), "A=1\nPORT=2\nB=3\n")
    assertEquals(EnvFile.set("A=1\r\n", Seq("PORT" -> "2")), "A=1\r\nPORT=2\r\n")
    assertEquals(EnvFile.set("", Seq("PORT" -> "2")), "PORT=2\n")
  }
}
