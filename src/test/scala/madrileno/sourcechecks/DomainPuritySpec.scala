package madrileno.sourcechecks

import cats.syntax.all.*
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class DomainPuritySpec extends AnyWordSpec with Matchers with EitherValues {

  private val exemptions: List[Exemption] = List()

  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")

  private lazy val found: List[SourceFinding] = DomainPurity.breaches(ProjectSources.main.value, rootPackage)

  private val advice = List(
    "Domain code holds values and decides; it runs nothing and knows no wire or table format. Run the effect in the service and pass its",
    "result in, declare a codec next to the router, repository or service that uses it, and keep a value as a type of its own.",
    "An import that has to stay goes in the exemptions of DomainPuritySpec, as",
    """Exemption("<path>", "<member, as printed after in>", "<why the domain needs it>")."""
  )

  "Domain packages" should {
    "import no effects, codecs, HTTP or database types, other layers or platform services" in {
      val breaches = SourceFinding.unexempted(found, exemptions)
      if (breaches.isEmpty) succeed else fail(SourceFinding.report("domain code imports more than values", breaches, advice))
    }

    "have no exemption left that covers nothing" in {
      SourceFinding.stale(found, exemptions) shouldBe empty
    }
  }

  "DomainPurity" should {
    val storage = """package app.utils.storage
                    |import cats.effect.IO
                    |opaque type StorageKey = String
                    |object StorageKey { def of(value: String): StorageKey = value }
                    |trait ObjectStore { def delete(key: StorageKey): IO[Unit] }""".stripMargin

    val table = """package app.utils.db
                  |import skunk.*
                  |trait Table
                  |case class Period(from: Int, to: Int)
                  |object Period { def asOf(day: Int): Fragment[Void] = sql"true" }""".stripMargin

    val money = """package app.utils.money
                  |import skunk.Codec
                  |case class Money(amount: BigDecimal)
                  |object Money { val codec: Codec[Money] = numeric.to[Money] }""".stripMargin

    def importing(names: String*) = {
      val domain = names.map(name => s"import $name").mkString("package app.shop.domain\n", "\n", "\ncase class Order(id: Int)")
      List(storage, table, money, domain).zipWithIndex
        .traverse { case (text, index) => ProjectSources.parse(s"$index.scala", text) }
        .map(DomainPurity.breaches(_, "app").map(_.text))
    }

    "find effects, codecs, HTTP and database types" in {
      importing("cats.effect.IO", "fs2.*", "io.circe.{Decoder, Json}", "pl.iterators.kebs.circe.*", "org.http4s.Uri", "skunk.Codec") shouldBe
        Right(List("cats.effect.IO", "fs2.*", "io.circe.Decoder", "pl.iterators.kebs.circe.*", "org.http4s.Uri", "skunk.Codec"))
    }

    "find other layers and the platform's services, codecs and tables" in {
      importing(
        "app.shop.services.OrderService",
        "app.main.Main",
        "app.utils.flags.repositories.FlagRow",
        "app.utils.json.JsonProtocol.*",
        "app.utils.storage.{ObjectStore, StorageKey}",
        "app.utils.storage.*",
        "app.utils.db.Table"
      ) shouldBe Right(
        List(
          "app.shop.services.OrderService",
          "app.main.Main",
          "app.utils.flags.repositories.FlagRow",
          "app.utils.json.JsonProtocol.*",
          "app.utils.storage.ObjectStore",
          "app.utils.storage.*",
          "app.utils.db.Table"
        )
      )
    }

    "leave values alone, whichever library or platform package they come from" in {
      importing(
        "java.time.Instant",
        "cats.data.NonEmptyList",
        "io.circe.Json",
        "app.user.domain",
        "app.user.domain.*",
        "app.utils.flags.domain.FlagKey",
        "app.utils.storage.StorageKey"
      ) shouldBe Right(Nil)
    }

    "leave a value alone whose companion object or file works with the database" in {
      importing("app.utils.money.Money", "app.utils.db.Period") shouldBe Right(Nil)
    }
  }
}
