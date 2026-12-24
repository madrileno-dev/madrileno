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
      .execute(
        sql"""SELECT CASE WHEN n.nspname = current_schema() THEN c.relname::text ELSE n.nspname || '.' || c.relname END,
                a.attname::text, COALESCE(b.typname, t.typname)::text,
                CASE WHEN c.relkind IN ('r', 'p', 'f') THEN NOT (a.attnotnull OR t.typnotnull) END,
                a.atthasdef OR a.attidentity <> '',
                ARRAY(SELECT pg_catalog.pg_get_constraintdef(k.oid) FROM pg_catalog.pg_constraint k
                      WHERE k.contype = 'c' AND k.conrelid = c.oid AND k.conkey = ARRAY[a.attnum])
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
              JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
              LEFT JOIN pg_catalog.pg_type b ON b.oid = t.typbasetype
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
              WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
                AND a.attnum > 0 AND NOT a.attisdropped"""
          .query((text *: text *: text *: bool.opt *: bool *: _text.map(_.flattenTo(List))).to[StoredColumn])
      )
  }

  private def found: IO[List[ColumnMismatch]] = stored.map(TableColumns.unreadable ++ TableColumns.mismatches(TableColumns.declared, _))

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
    val owner: Column[String]        = column("owner", text)
    val removed: Column[String]      = column("removed", text)

    def mapping: (List[Column[?]], Codec[ProbeRow]) = (id, code, tags, price, note)
  }

  private object ProbeElsewhereTable extends Table[UUID]("probe.elsewhere") {
    val id: Column[UUID] = column("id", uuid)

    def mapping: (List[Column[?]], Codec[UUID]) = (List(id), id.c)
  }

  private enum Size { case Small, Large }

  private object ProbeEnumTable extends Table[Size]("probe_enum") {
    val same: Column[Size]               = column("same", text.asEnum[Size])
    val narrower: Column[Size]           = column("narrower", varchar(9).asEnum[Size])
    val wider: Column[Option[Size]]      = column("wider", text.asEnum[Size].opt)
    val several: Column[List[Size]]      = column("several", listOf(text.asEnum[Size]))
    val severalWider: Column[List[Size]] = column("several_wider", listOf(text.asEnum[Size]))
    val narrowed: Column[Size]           = column("narrowed", text.asEnum[Size])
    val pattern: Column[Size]            = column("pattern", text.asEnum[Size])

    def mapping: (List[Column[?]], Codec[Size]) = (List(same, narrower, wider, several, severalWider, narrowed, pattern), same.c)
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
      TableColumns.declared.map(_.table) should contain("scheduled_task")
    }

    "match the migrated schema" in {
      found.asserting { all =>
        val drifted = all.filterNot(mismatch => exemptions.contains(mismatch.column))
        val lines   = drifted.map(mismatch => s"  ${mismatch.column}: ${mismatch.text}") ++ List(
          "Change the Table object or the migration, whichever is wrong. A value the codec can't read fails every query that returns its row:",
          "before an enum loses a case, a migration takes it out of the rows and the constraint, spread over deploys as doc `deployment` says.",
          "What has to differ goes in the exemptions of TableColumnsSpec,",
          """as "<name, as printed before the colon>" -> "<why>"."""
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
        _ shouldBe List(
          ColumnMismatch("probe_column.removed", "the table has no such column"),
          ColumnMismatch("probe_column.owner", "the column is NOT NULL without a default, and no Table object maps it")
        )
      }
    }

    "find a table of another schema and see through a domain type" in {
      val create = withSession {
        val session = summon[Session[IO]]
        session.execute(sql"CREATE SCHEMA probe".command) *>
          session.execute(sql"CREATE DOMAIN probe.identifier AS UUID NOT NULL".command) *>
          session.execute(sql"CREATE TABLE probe.elsewhere (id probe.identifier)".command)
      }
      (create *> stored).map(TableColumns.mismatches(TableColumns.declaredBy(ProbeElsewhereTable), _)).asserting(_ shouldBe empty)
    }

    "find a value that a constraint allows and the codec can't read" in {
      val create = withSession {
        summon[Session[IO]].execute(sql"""CREATE TABLE probe_enum (
                  same TEXT NOT NULL CHECK (same IN ('Small', 'Large')),
                  narrower VARCHAR(9) NOT NULL CHECK (narrower IN ('Small')) CHECK (narrower <> 'Huge'),
                  wider TEXT CHECK (wider IN ('Small', 'It''s big')),
                  several TEXT[] NOT NULL CHECK (several <@ ARRAY['Small', 'Large']),
                  several_wider TEXT[] NOT NULL CHECK (several_wider <@ ARRAY['Small', 'Huge']),
                  narrowed TEXT NOT NULL CHECK (narrowed IN ('Small', 'Huge')) CHECK (narrowed IN ('Small', 'Large')),
                  pattern TEXT NOT NULL CHECK (pattern ~ '^[A-Z]' AND lower(pattern) IN ('small', 'large'))
                )""".command)
      }
      (create *> stored).map(TableColumns.mismatches(TableColumns.declaredBy(ProbeEnumTable), _)).asserting {
        _ shouldBe List(
          ColumnMismatch("probe_enum.wider", "the constraint allows 'It's big', which the codec can't read"),
          ColumnMismatch("probe_enum.several_wider", "the constraint allows 'Huge', which the codec can't read")
        )
      }
    }

    "name a table it can't read" in {
      IO(TableColumns.load(List(ProbeTable.getClass))).asserting { case (unreadable, tables) =>
        unreadable.map(_.column) shouldBe List(ProbeTable.getClass.getName)
        tables shouldBe empty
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

    "leave a second reading of a NOT NULL column alone, as an outer join needs one with .opt" in {
      val joined = DeclaredColumn("item", "id", List("uuid"), nullable = true, mapped = false)
      IO(TableColumns.mismatches(joined :: declared, matching)).asserting(_ shouldBe Nil)
    }
  }
}
