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
      .execute(sql"""SELECT CASE WHEN n.nspname = current_schema() THEN c.relname::text ELSE n.nspname || '.' || c.relname END,
                a.attname::text, pg_catalog.pg_get_constraintdef(k.oid)
              FROM pg_catalog.pg_constraint k
              JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND k.conkey = ARRAY[a.attnum]
              WHERE k.contype = 'c'""".query(text ~ text ~ text))
      .map(
        _.map { case table ~ column ~ definition => (table, column) -> PersistedEnums.allowedBy(definition) }
          .filter { case (_, values) => values.nonEmpty }
          .groupMapReduce(_._1)(_._2)(_ intersect _)
      )
  }

  private def columns: IO[EnumColumns] =
    IO.fromEither(ProjectSources.main.map(PersistedEnums.in).left.map(new IllegalStateException(_)))

  private def found: IO[List[SourceFinding]] =
    for {
      stored  <- columns
      allowed <- allowedValues
    } yield stored.unreadable ++ stored.readable.flatMap(column => column.mismatch(allowed.get(column.table -> column.column)))

  private val advice = List(
    "An enum stored with text.asEnum is written as its case name, and a row holding a name the enum no longer has fails to decode.",
    "The column's constraint lists the enum's cases: CHECK (status IN ('Open', 'Closed')). To change it, a migration drops the constraint,",
    "updates the rows that hold a renamed or removed case and adds the new constraint. An older version still runs while you deploy, so",
    "spread that over deploys as doc `deployment` says. Write asEnum[X] in the column it belongs to, and take the codec from there",
    "(table.status.c) in other queries. A column that can't follow this goes in the exemptions of PersistedEnumsSpec, as",
    """Exemption("<path>", "<member, as printed after in>", "<why the schema doesn't list the cases>")."""
  )

  "Columns stored with text.asEnum" should {
    "be found" in {
      columns.asserting(_.readable.map(column => (column.table, column.column)) should contain("outbox_delivery" -> "status"))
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
                )""".command) *>
          session.execute(sql"CREATE SCHEMA probe".command) *>
          session.execute(sql"CREATE TABLE probe.elsewhere (one TEXT CHECK (one IN ('A')))".command)
      } *> allowedValues.asserting { allowed =>
        allowed.get("probe.elsewhere" -> "one") shouldBe Some(Set("A"))
        List("many", "one", "sized", "pattern").map(column => allowed.get("probe_enum" -> column)) shouldBe
          List(Some(Set("A", "It's")), Some(Set("A")), Some(Set("A", "B")), None)
      }
    }
  }

  "PersistedEnums" should {
    def in(sources: String*): EnumColumns =
      PersistedEnums.in(sources.toList.zipWithIndex.map((text, i) => ProjectSources.parse(s"R$i.scala", text).value))

    def table(columns: String, imports: String = "import app.shop.domain.*"): String =
      s"""package app.shop.repositories
         |$imports
         |object OrderTable extends Table[OrderRow]("\\"order\\"") with IdTable[OrderRow, OrderId] {
         |  $columns
         |}""".stripMargin

    val status  = """val status: Column[Option[Status]] = column("status", text.asEnum[Status].opt)"""
    val inOrder = "package app.shop.domain\nobject Order { enum Status { case Open } }"
    val inUser  = "package app.user.domain\nenum Status { case Active }"

    "read the table, the column and the enum's cases" in {
      val found = in(
        table(s"val note: Column[String] = column(\"note\", text)\n  $status"),
        "package app.shop.domain\nenum Status(val code: Int) {\n  case Open extends Status(1)\n  case Paid, Sent\n  def f = 1\n}"
      )
      found.readable.map(column => (column.table, column.column, column.cases, column.finding.member)) shouldBe
        List(("order", "status", Set("Open", "Paid", "Sent"), "OrderTable.status"))
      found.unreadable shouldBe Nil
    }

    "take the enum that the name stands for when several have it" in {
      def cases(columnType: String, imports: String) =
        in(table(s"val status = column(\"status\", text.asEnum[$columnType])", imports), inOrder, inUser).readable.map(_.cases)

      cases("Order.Status", "import app.shop.domain.*\nimport app.user.domain.*") shouldBe List(Set("Open"))
      cases("Status", "import app.shop.domain.Order.Status\nimport app.user.domain.*") shouldBe List(Set("Open"))
      cases("Status", "import app.shop.domain.Order\nimport app.user.domain.*") shouldBe List(Set("Active"))
      cases("OrderStatus", "import app.shop.domain.Order.Status as OrderStatus") shouldBe List(Set("Open"))
    }

    "read a table built on another base class" in {
      in(s"package app\nclass OrderTable extends AuditedTable[OrderRow](\"order\") {\n  $status\n}", inOrder).readable.map(_.table) shouldBe List(
        "order"
      )
    }

    "report an asEnum it can't connect to a column or an enum" in {
      def unreadable(sources: String*) = in(sources*).unreadable.map(finding => (finding.line, finding.member))

      unreadable(table("private val codec = text.asEnum[Status]\n  val status = column(\"status\", codec)"), inOrder) shouldBe List(
        (4, "OrderTable.codec")
      )
      unreadable(table("val status: Column[Status] = column(\"status\", text.asEnum)"), inOrder) shouldBe List((4, "OrderTable.status"))
      unreadable(table(status, "import com.library.Status"), inUser) shouldBe List((4, "OrderTable.status"))
      unreadable(table(status, "import app.*"), inOrder, inUser) shouldBe List((4, "OrderTable.status"))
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
