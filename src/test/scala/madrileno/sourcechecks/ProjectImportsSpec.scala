package madrileno.sourcechecks

import cats.syntax.all.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ProjectImportsSpec extends AnyWordSpec with Matchers {
  private def importsOf(source: String): Either[String, List[ProjectImport]] =
    ProjectSources.parse("R.scala", source).map(ProjectImports.in(_, "app"))

  private def found(rule: List[ProjectImport] => List[SourceFinding])(source: String): Either[String, List[String]] =
    importsOf(source).map(rule(_).map(finding => s"${finding.line} ${finding.text}"))

  "ProjectImports" should {
    "read each imported name of the project with its line and where it is imported" in {
      importsOf("""package app.shop.services
                  |import app.main.{AppConfig, Environment as Env}
                  |import java.util.UUID
                  |object R {
                  |  def f = {
                  |    import app.user.domain.*
                  |    1
                  |  }
                  |}""".stripMargin).map(_.map(i => (i.from.mkString("."), i.target.mkString("."), i.finding.line, i.finding.member))) shouldBe Right(
        List(
          ("shop.services", "main.AppConfig", 2, "imports"),
          ("shop.services", "main.Environment", 2, "imports"),
          ("shop.services", "user.domain.*", 6, "R.f")
        )
      )
    }

    "read nested package clauses as one package, and skip files of other packages" in {
      importsOf("package app\npackage utils.http\nimport app.main.X").map(_.map(_.from)) shouldBe Right(List(List("utils", "http")))
      importsOf("package apple.utils\nimport app.main.X") shouldBe Right(Nil)
    }
  }

  "ModuleBoundaries" should {
    val contracts = Set("auth.domain.AuthContext")
    val modules   = Set(List("shop"), List("stock"), List("stock", "returns"), List("utils", "flags"))

    def importsIn(from: String, names: String*): Either[String, List[ProjectImport]] =
      importsOf(names.map(name => s"import $name").mkString(s"package $from\n", "\n", "\nclass R"))

    def ownedByOthersBut(published: String*)(from: String, names: String*): Either[String, List[String]] =
      importsIn(from, names*).map(ModuleBoundaries.ownedByAnotherModule(_, modules, published.toSet).map(_.text))

    def ownedByOthers(from: String, names: String*): Either[String, List[String]] = ownedByOthersBut()(from, names*)

    "find the modules by their traits, but not in main" in {
      List(
        "package app.shop\ntrait ShopModule",
        "package app.stock.returns\ntrait ReturnsModule extends TaskProvider",
        "package app.stock.domain\nsealed trait StockModule",
        "package app.main\ntrait SeedModule",
        "package other.shop\ntrait OtherModule"
      ).traverse(ProjectSources.parse("M.scala", _)).map(ModuleBoundaries.modules(_, "app")) shouldBe Right(
        Set(List("shop"), List("stock", "returns"))
      )
    }

    "find what the platform imports from modules and main, except its contracts" in {
      found(ModuleBoundaries.platformReachingUp(_, contracts))("""package app.utils.http
                                                                 |import app.auth.domain.{AuthContext, InternalJwt}
                                                                 |import app.auth.domain.AuthContext.given
                                                                 |import app.auth.domain.*
                                                                 |import app.main
                                                                 |import app.utils.json.JsonProtocol""".stripMargin) shouldBe
        Right(List("2 app.auth.domain.InternalJwt", "4 app.auth.domain.*", "5 app.main"))
    }

    "report a contract the platform no longer uses" in {
      importsOf("package app.shop\nimport app.auth.domain.AuthContext").map(ModuleBoundaries.unusedContracts(_, contracts)) shouldBe Right(contracts)
      importsOf("package app.utils.http\nimport app.auth.domain.AuthContext").map(ModuleBoundaries.unusedContracts(_, contracts)) shouldBe Right(
        Set.empty
      )
    }

    "find what modules import from main, leaving main itself alone" in {
      val importsMain = "import app.main.Environment"
      found(ModuleBoundaries.compositionUsedOutside)(s"package app.shop.routers.dto\n$importsMain") shouldBe Right(List("2 app.main.Environment"))
      found(ModuleBoundaries.compositionUsedOutside)(s"package app.main.tools\n$importsMain") shouldBe Right(Nil)
    }

    "find what a layer imports from its module's root package" in {
      found(ModuleBoundaries.layersReachingModuleRoot)("""package app.shop.services
                                                         |import app.shop.ShopConfig
                                                         |import app.shop.ShopConfig.given
                                                         |import app.shop.*
                                                         |import app.shop.domain.Order
                                                         |import app.shop.repositories
                                                         |import app.user.UserModule""".stripMargin) shouldBe
        Right(List("2 app.shop.ShopConfig", "3 app.shop.ShopConfig.given", "4 app.shop.*"))
    }

    "let the module trait and the platform's packages import from their own root" in {
      found(ModuleBoundaries.layersReachingModuleRoot)("package app.shop\nimport app.shop.ShopConfig") shouldBe Right(Nil)
      found(ModuleBoundaries.layersReachingModuleRoot)("package app.utils.events.outbox\nimport app.utils.Tools") shouldBe Right(Nil)
    }

    "find the routers, DTOs and rejections of another module, in whatever package it keeps them" in {
      ownedByOthers("app.shop.routers", "app.stock.routers.StockErrors", "app.stock.routers.dto.{ItemDto, ShelfDto}", "app.stock.http.*") shouldBe
        Right(List("app.stock.routers.StockErrors", "app.stock.routers.dto.ItemDto", "app.stock.routers.dto.ShelfDto", "app.stock.http.*"))
    }

    "tell a module from the one whose package it is in" in {
      ownedByOthers("app.stock.returns.routers", "app.stock.routers.StockErrors", "app.stock.returns.routers.dto.ReturnDto") shouldBe
        Right(List("app.stock.routers.StockErrors"))
      ownedByOthers("app.stock.routers", "app.stock.returns.routers.dto.ReturnDto") shouldBe Right(List("app.stock.returns.routers.dto.ReturnDto"))
    }

    "leave the layers modules share, their root package and the platform" in {
      ownedByOthers(
        "app.shop.services",
        "app.stock.domain.Item",
        "app.stock.services.StockService",
        "app.stock.repositories.StockRepository",
        "app.stock.gateways.Courier",
        "app.stock.StockProvider",
        "app.stock.*",
        "app.utils.http.BaseRouter",
        "app.utils.flags.routers.FlagRouter"
      ) shouldBe Right(Nil)
    }

    "leave the wiring in main, and the platform, which has a rule of its own" in {
      ownedByOthers("app.main", "app.stock.routers.StockRouter") shouldBe Right(Nil)
      ownedByOthers("app.utils.http", "app.stock.routers.StockRouter") shouldBe Right(Nil)
    }

    "leave what a module publishes, by its name" in {
      ownedByOthersBut("stock.http.StockErrors")("app.shop.routers", "app.stock.http.{StockErrors, ItemDto}", "app.stock.http.*") shouldBe
        Right(List("app.stock.http.ItemDto", "app.stock.http.*"))
    }

    "find a publication that only its own module imports" in {
      val published = Set("stock.http.StockErrors", "stock.http.ShelfErrors")
      (importsIn("app.shop.routers", "app.stock.http.StockErrors"), importsIn("app.stock.routers", "app.stock.http.ShelfErrors"))
        .mapN((shop, stock) => ModuleBoundaries.unusedPublications(shop ++ stock, modules, published)) shouldBe Right(Set("stock.http.ShelfErrors"))
    }
  }
}
