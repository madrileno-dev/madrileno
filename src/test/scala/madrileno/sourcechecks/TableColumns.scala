package madrileno.sourcechecks

import madrileno.utils.db.dsl.Table
import org.reflections.Reflections

import scala.jdk.CollectionConverters.*

private[sourcechecks] final case class DeclaredColumn(
  table: String,
  name: String,
  types: List[String],
  nullable: Boolean)

private[sourcechecks] final case class StoredColumn(
  table: String,
  name: String,
  dataType: String,
  nullable: Option[Boolean],
  hasDefault: Boolean)

private[sourcechecks] final case class ColumnMismatch(column: String, text: String)

private[sourcechecks] object TableColumns {
  val digest: String = SourcesDigest.value

  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")
  private val mainClasses = classOf[Table[?]].getProtectionDomain.getCodeSource.getLocation

  lazy val declared: List[DeclaredColumn] =
    new Reflections(rootPackage)
      .getSubTypesOf(classOf[Table[?]])
      .asScala
      .toList
      .filter(_.getProtectionDomain.getCodeSource.getLocation == mainClasses)
      .filter(_.getName.endsWith("$"))
      .map(table => table.getField("MODULE$").get(table))
      .collect { case table: Table[?] => table }
      .flatMap(declaredBy)

  def declaredBy(table: Table[?]): List[DeclaredColumn] = table.columns.map { column =>
    val types = column.codec.types
    DeclaredColumn(
      unquoted(column.tableName),
      unquoted(column.name),
      types.map(_.name.takeWhile(_ != '(')),
      nullable = column.codec.decode(0, types.map(_ => None)).isRight
    )
  }

  def mismatches(declared: List[DeclaredColumn], stored: List[StoredColumn]): List[ColumnMismatch] = {
    val storedByTable   = stored.groupBy(_.table)
    val declaredByTable = declared.groupBy(_.table)
    declaredByTable.toList.sortBy(_._1).flatMap { case (table, columns) =>
      storedByTable.get(table) match {
        case None         => List(ColumnMismatch(table, "the schema has no such table"))
        case Some(actual) =>
          val byName = actual.map(column => column.name -> column).toMap
          columns.flatMap(column => compared(column, byName.get(column.name))) ++ unwritten(columns, actual)
      }
    }
  }

  private def compared(declared: DeclaredColumn, stored: Option[StoredColumn]): List[ColumnMismatch] = {
    val texts = stored match {
      case None         => List("the table has no such column")
      case Some(actual) =>
        val dataType =
          Option.when(declared.types != List(actual.dataType))(s"the codec is ${declared.types.mkString(", ")}, the column is ${actual.dataType}")
        val nulls = actual.nullable.filter(_ != declared.nullable).map {
          case true  => "the column is nullable, the codec has no .opt"
          case false => "the codec has .opt, the column is NOT NULL"
        }
        dataType.toList ++ nulls
    }
    texts.map(ColumnMismatch(s"${declared.table}.${declared.name}", _))
  }

  private def unwritten(declared: List[DeclaredColumn], stored: List[StoredColumn]): List[ColumnMismatch] =
    stored
      .filter(column => column.nullable.contains(false) && !column.hasDefault && !declared.exists(_.name == column.name))
      .map(column => ColumnMismatch(s"${column.table}.${column.name}", "the column is NOT NULL without a default, and no Table object has it"))

  private def unquoted(name: String): String = name.replace("\"", "")
}
