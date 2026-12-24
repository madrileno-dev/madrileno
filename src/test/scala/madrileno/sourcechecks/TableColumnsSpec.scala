package madrileno.sourcechecks

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.TestTransactor
import madrileno.utils.db.dsl.{Column, Table}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*

import java.util.UUID

class TableColumnsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private val exemptions: Map[String, String] = Map.empty

  private def stored: IO[List[StoredColumn]] = withSession {
    summon[Session[IO]]
      .execute(sql"""SELECT c.relname::text, a.attname::text, t.typname::text,
                CASE WHEN c.relkind IN ('r', 'p', 'f') THEN NOT a.attnotnull END,
                a.atthasdef OR a.attidentity <> ''
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
              JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              WHERE n.nspname = current_schema() AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                AND a.attnum > 0 AND NOT a.attisdropped""".query((text *: text *: text *: bool.opt *: bool).to[StoredColumn]))
  }

  private def found: IO[List[ColumnMismatch]] = stored.map(TableColumns.mismatches(TableColumns.declared, _))

  private final case class ProbeRow(
    id: UUID,
    code: String,
    tags: List[String],
    price: BigDecimal,
    note: Option[String])

  private object ProbeTable extends Table[ProbeRow]("\"probe_column\"") {
    val id: Column[UUID]             = column("id", uuid)
    val code: Column[String]         = column("code", varchar(9))
    val tags: Column[List[String]]   = column("tags", listOf(text))
    val price: Column[BigDecimal]    = column("\"price\"", numeric(10, 2))
    val note: Column[Option[String]] = column("note", text.opt)

    def mapping: (List[Column[?]], Codec[ProbeRow]) = (id, code, tags, price, note)
  }

  private val declared =
    List(DeclaredColumn("item", "id", List("uuid"), nullable = false), DeclaredColumn("item", "note", List("text"), nullable = true))
  private val matching = List(
    StoredColumn("item", "id", "uuid", nullable = Some(false), hasDefault = false),
    StoredColumn("item", "note", "text", nullable = Some(true), hasDefault = false)
  )

  private def mismatches(stored: List[StoredColumn]): List[String] =
    TableColumns.mismatches(declared, stored).map(mismatch => s"${mismatch.column}: ${mismatch.text}")

  "Table objects in src/main" should {
    "be found" in {
      TableColumns.declared.map(_.table) should contain allOf ("user", "scheduled_task")
    }

    "match the migrated schema" in {
      found.asserting { all =>
        val drifted = all.filterNot(mismatch => exemptions.contains(mismatch.column))
        val lines   = drifted.map(mismatch => s"  ${mismatch.column}: ${mismatch.text}") ++ List(
          "Change the Table object or the migration, whichever is wrong. A column that has to differ goes in the exemptions of",
          """TableColumnsSpec, as "<table>.<column>" -> "<why>"."""
        )
        if (drifted.isEmpty) succeed else fail(lines.mkString("Table objects and the schema disagree:\n", "\n", ""))
      }
    }

    "have no exemption left that covers nothing" in {
      found.asserting(all => exemptions.keySet -- all.map(_.column) shouldBe empty)
    }
  }

  "The comparison" should {
    "read types and nulls the way Postgres names them" in {
      val create = withSession {
        summon[Session[IO]].execute(sql"""CREATE TABLE probe_column (
                  id UUID PRIMARY KEY,
                  code VARCHAR(9) NOT NULL,
                  tags TEXT[] NOT NULL,
                  price NUMERIC(10, 2) NOT NULL,
                  note TEXT,
                  number INT NOT NULL GENERATED ALWAYS AS IDENTITY,
                  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                  owner TEXT NOT NULL
                )""".command)
      }
      (create *> stored).map(TableColumns.mismatches(TableColumns.declaredBy(ProbeTable), _)).asserting {
        _ shouldBe List(ColumnMismatch("probe_column.owner", "the column is NOT NULL without a default, and no Table object has it"))
      }
    }

    "leave out nulls in a view, which has no NOT NULL" in {
      val create = withSession {
        summon[Session[IO]].execute(sql"CREATE VIEW probe_view AS SELECT task_name FROM scheduled_task".command)
      }
      (create *> stored)
        .map(TableColumns.mismatches(List(DeclaredColumn("probe_view", "task_name", List("text"), nullable = false)), _))
        .asserting(_ shouldBe empty)
    }

    "find nothing when the columns match" in {
      IO(mismatches(matching)).asserting(_ shouldBe empty)
    }

    "find a table or a column the schema doesn't have" in {
      IO((mismatches(Nil), mismatches(matching.take(1))))
        .asserting(_ shouldBe (List("item: the schema has no such table"), List("item.note: the table has no such column")))
    }

    "find another type" in {
      IO(mismatches(matching.map(_.copy(dataType = "text")))).asserting(_ shouldBe List("item.id: the codec is uuid, the column is text"))
    }

    "find nullability that differs either way" in {
      IO(mismatches(matching.map(column => column.copy(nullable = column.nullable.map(!_)))))
        .asserting(_ shouldBe List("item.id: the column is nullable, the codec has no .opt", "item.note: the codec has .opt, the column is NOT NULL"))
    }
  }
}
