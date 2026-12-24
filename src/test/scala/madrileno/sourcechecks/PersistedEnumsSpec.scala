package madrileno.sourcechecks

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.TestTransactor
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

class PersistedEnumsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with EitherValues with TestTransactor {

  private val exemptions: List[Exemption] = List()

  private def allowedValues: IO[Map[(String, String), Set[String]]] = withSession {
    summon[Session[IO]]
      .execute(sql"""SELECT c.relname::text, a.attname::text, pg_catalog.pg_get_constraintdef(k.oid)
              FROM pg_catalog.pg_constraint k
              JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND k.conkey = ARRAY[a.attnum]
              WHERE n.nspname = current_schema() AND k.contype = 'c'""".query(text ~ text ~ text))
      .map(
        _.map { case table ~ column ~ definition => (table, column) -> PersistedEnums.allowedBy(definition) }
          .filter { case (_, values) => values.nonEmpty }
          .groupMapReduce(_._1)(_._2)(_ intersect _)
      )
  }

  private def columns: IO[List[EnumColumn]] =
    IO.fromEither(ProjectSources.main.flatMap(PersistedEnums.in).left.map(new IllegalStateException(_)))

  private def found: IO[List[SourceFinding]] =
    for {
      stored  <- columns
      allowed <- allowedValues
    } yield stored.flatMap(column => column.mismatch(allowed.get(column.table -> column.column)))

  private val advice = List(
    "An enum stored with text.asEnum is written as its case name, and a row holding a name the enum no longer has fails to decode.",
    "In a migration, update the rows that hold a renamed or removed case, then make the column's constraint list the enum's cases:",
    "CHECK (status IN ('Open', 'Closed')). A column that can't have one goes in the exemptions of PersistedEnumsSpec, as",
    """Exemption("<path>", "<member, as printed after in>", "<why the schema doesn't list the cases>")."""
  )

  "Columns stored with text.asEnum" should {
    "be found" in {
      columns.asserting(_.map(column => (column.table, column.column)) should contain("outbox_delivery" -> "status"))
    }

    "have a CHECK constraint that lists the enum's cases" in {
      found.asserting { findings =>
        val drifted = SourceFinding.unexempted(findings, exemptions)
        if (drifted.isEmpty) succeed else fail(SourceFinding.report("enums and the schema disagree", drifted, advice))
      }
    }

    "have no exemption left that covers nothing" in {
      found.asserting(findings => SourceFinding.stale(findings, exemptions) shouldBe empty)
    }

    "be compared with the constraint as Postgres prints it" in {
      withSession {
        val session = summon[Session[IO]]
        session
          .execute(sql"""CREATE TABLE probe_enum (
                  many TEXT CHECK (many IN ('A', 'It''s')),
                  one TEXT CHECK (one IN ('A')),
                  sized VARCHAR(9) CHECK (sized IN ('A', 'B')),
                  pattern TEXT CHECK (pattern ~ '^[A-Z]+$$')
                )""".command)
          .void
      } *> allowedValues.asserting { allowed =>
        List("many", "one", "sized", "pattern").map(column => allowed.get("probe_enum" -> column)) shouldBe
          List(Some(Set("A", "It's")), Some(Set("A")), Some(Set("A", "B")), None)
      }
    }
  }

  "PersistedEnums" should {
    def in(sources: String*) =
      PersistedEnums
        .in(sources.toList.zipWithIndex.map((text, i) => ProjectSources.parse(s"R$i.scala", text).value))
        .map(_.map(column => (column.table, column.column, column.cases, column.finding.member)))

    val table =
      """package app.shop.repositories
        |import app.shop.domain.*
        |object OrderTable extends Table[OrderRow]("\"order\"") with IdTable[OrderRow, OrderId] {
        |  val note: Column[String] = column("note", text)
        |  val status: Column[Option[Status]] = column("status", text.asEnum[Status].opt)
        |}""".stripMargin

    "read the table, the column and the enum's cases" in {
      in(table, "package app.shop.domain\nenum Status(val code: Int) {\n  case Open extends Status(1)\n  case Paid, Sent\n  def f = 1\n}") shouldBe
        Right(List(("order", "status", Set("Open", "Paid", "Sent"), "OrderTable.status")))
    }

    "take the imported one of several enums with the same name, and fail when none is" in {
      in(table, "package app.user\nenum Status { case Active }", "package app.shop.domain\nenum Status { case Open }").map(_.map(_._3)) shouldBe
        Right(List(Set("Open")))
      in(table, "package app.user\nenum Status { case Active }", "package app.auth\nenum Status { case Open }") shouldBe
        Left("R0.scala:5 can't tell which enum Status is")
    }

    "say how the enum and the constraint differ" in {
      val column = EnumColumn("order", "status", "Status", Set("Open", "Paid"), SourceFinding("R.scala", 1, "OrderTable.status", ""))
      column.mismatch(Some(Set("Open", "Paid"))) shouldBe None
      column.mismatch(None).map(_.text) shouldBe Some("order.status: no CHECK lists the cases of Status: Open, Paid")
      column.mismatch(Some(Set("Open", "Closed"))).map(_.text) shouldBe Some(
        "order.status: the CHECK for Status rejects Paid and still allows Closed"
      )
    }
  }
}
