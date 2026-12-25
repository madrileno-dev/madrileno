package init

class RenameSuite extends munit.FunSuite {
  private def renamed(text: String): String = Rename("Wine-Cellar", "winecellar")(text)

  test("package references get the package") {
    assertEquals(renamed("import madrileno.user.domain.User"), "import winecellar.user.domain.User")
    assertEquals(renamed("""testOnly madrileno.*"""), "testOnly winecellar.*")
    assertEquals(renamed("logs/madrileno.log"), "logs/winecellar.log")
  }

  test("the name on its own gets the project's name") {
    assertEquals(renamed("PG_DATABASE=madrileno"), "PG_DATABASE=Wine-Cellar")
    assertEquals(renamed("madrileno-postgres:/var/lib"), "Wine-Cellar-postgres:/var/lib")
    assertEquals(renamed("../madrileno/target"), "../Wine-Cellar/target")
  }

  test("a bucket gets the name in a form that S3 accepts") {
    val bucket = Rename("My_Wine-Cellar", "mywinecellar")
    assertEquals(bucket("S3_BUCKET=madrileno"), "S3_BUCKET=my-wine-cellar")
    assertEquals(bucket("S3_BUCKET: ${S3_BUCKET:-madrileno}"), "S3_BUCKET: ${S3_BUCKET:-my-wine-cellar}")
    assertEquals(bucket("""    bucket = "madrileno""""), """    bucket = "my-wine-cellar"""")
  }

  test("source directories get the package") {
    assertEquals(renamed("src/main/scala/madrileno/<module>/"), "src/main/scala/winecellar/<module>/")
    assertEquals(renamed("src/{main,test}/scala/madrileno/user"), "src/{main,test}/scala/winecellar/user")
    assertEquals(renamed("src/main/scala/madrileno"), "src/main/scala/winecellar")
  }

  test("the template's own repositories, website and files keep their names") {
    List(
      "https://github.com/madrileno-dev/madrileno/blob/main/docs/http.md",
      "[`madrileno-dev/madrileno-frontend`](https://github.com/madrileno-dev/madrileno-frontend.git)",
      "madrileno-dev/madrileno-dev.github.io",
      "[demo](https://github.com/madrileno-dev/madrileno/tree/main/src/main/scala/madrileno/auction)",
      "https://madrileno.dev/manifesto/",
      "!.madrileno-ref",
      ".madrileno-mcp/repo/",
      "madrileno_doc(\"http\")",
      "<!-- madrileno:workspace begin -->"
    ).foreach(text => assertEquals(renamed(text), text))
  }

  test("a repository's name ends where its link does") {
    assertEquals(
      renamed("[repo](https://github.com/madrileno-dev/madrileno) and madrileno, `madrileno-dev/madrileno-mobile` or madrileno"),
      "[repo](https://github.com/madrileno-dev/madrileno) and Wine-Cellar, `madrileno-dev/madrileno-mobile` or Wine-Cellar"
    )
  }

  test("the npm scope of the generated contracts follows the project") {
    assertEquals(renamed("@madrileno-dev/orpc-contracts"), "@Wine-Cellar-dev/orpc-contracts")
  }

  test("a project name with characters that mean something in a replacement is taken literally") {
    assertEquals(Rename("a$1", "a1")("madrileno and madrileno.user"), "a$1 and a1.user")
  }
}
