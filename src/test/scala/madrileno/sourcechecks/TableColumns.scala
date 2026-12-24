package madrileno.sourcechecks

import madrileno.utils.db.dsl.{Column, Table}
import org.reflections.Reflections

import java.lang.reflect.Modifier
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.matching.Regex

private[sourcechecks] final case class DeclaredColumn(
  table: String,
  name: String,
  types: List[String],
  nullable: Boolean,
  mapped: Boolean = true,
  reads: String => Boolean = _ => true)

private[sourcechecks] final case class StoredColumn(
  table: String,
  name: String,
  dataType: String,
  nullable: Option[Boolean],
  hasDefault: Boolean,
  constraints: List[String] = Nil) {
  def listedValues: List[String] =
    constraints.map(TableColumns.valuesListedIn(_, name)).filter(_.nonEmpty).reduceOption(_ intersect _).getOrElse(Nil)
}

private[sourcechecks] final case class ColumnMismatch(column: String, text: String)

private[sourcechecks] object TableColumns {
  val digest: String = SourcesDigest.value

  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")
  private val mainClasses = classOf[Table[?]].getProtectionDomain.getCodeSource.getLocation

  private lazy val loaded: (List[ColumnMismatch], List[Table[?]]) = load(
    new Reflections(rootPackage)
      .getSubTypesOf(classOf[Table[?]])
      .asScala
      .toList
      .filter(_.getProtectionDomain.getCodeSource.getLocation == mainClasses)
  )

  lazy val unreadable: List[ColumnMismatch] = loaded._1
  lazy val declared: List[DeclaredColumn]   = loaded._2.flatMap(declaredBy)

  def load(classes: List[Class[?]]): (List[ColumnMismatch], List[Table[?]]) =
    classes.filterNot(table => Modifier.isAbstract(table.getModifiers)).sortBy(_.getName).partitionMap { table =>
      table.getFields
        .find(_.getName == "MODULE$")
        .map(_.get(table))
        .collect { case instance: Table[?] => instance }
        .toRight(
          ColumnMismatch(
            table.getName,
            "only an object can be read, at the top level or inside another object. Move the table there, or make a base class abstract"
          )
        )
    }

  def declaredBy(table: Table[?]): List[DeclaredColumn] = {
    val members = table.getClass.getMethods.toList
      .filter(member => member.getParameterCount == 0 && member.getReturnType == classOf[Column[?]])
      .map(_.invoke(table))
      .collect { case column: Column[?] => column }
    table.columns.map(described(_, mapped = true)) ++ members.distinct.diff(table.columns).map(described(_, mapped = false)).sortBy(_.name)
  }

  private def described(column: Column[?], mapped: Boolean): DeclaredColumn = {
    val types = column.codec.types
    DeclaredColumn(
      unquoted(column.tableName).stripPrefix("public."),
      unquoted(column.name),
      types.map(_.name.takeWhile(_ != '(')),
      nullable = column.codec.decode(0, types.map(_ => None)).isRight,
      mapped,
      reads = value => {
        val stored = if (types.exists(_.name.startsWith("_"))) s"""{"$value"}""" else value
        Try(column.codec.decode(0, List(Some(stored)))).toOption.exists(_.isRight)
      }
    )
  }

  def valuesListedIn(constraint: String, column: String): List[String] = {
    val list = s"""CHECK \\(+"?${Regex.quote(column)}"?\\)?(?:::[a-z ]+(?:\\[\\])?)? (?:= ANY|<@) \\(*ARRAY\\[([^\\]]*)\\]""".r
    list
      .findPrefixMatchOf(constraint)
      .toList
      .flatMap(found => """'((?:[^']|'')*)'::""".r.findAllMatchIn(found.group(1)).map(_.group(1).replace("''", "'")))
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
        val nulls = (actual.nullable, declared.nullable) match {
          case (Some(true), false)                    => Some("the column is nullable, the codec has no .opt")
          case (Some(false), true) if declared.mapped => Some("the codec has .opt, the column is NOT NULL")
          case _                                      => None
        }
        val values = actual.listedValues.filterNot(declared.reads).map(value => s"the constraint allows '$value', which the codec can't read")
        dataType.toList ++ nulls ++ (if (dataType.isEmpty) values else Nil)
    }
    texts.map(ColumnMismatch(s"${declared.table}.${declared.name}", _))
  }

  private def unwritten(declared: List[DeclaredColumn], stored: List[StoredColumn]): List[ColumnMismatch] =
    stored
      .filter(column => column.nullable.contains(false) && !column.hasDefault && !declared.exists(found => found.mapped && found.name == column.name))
      .map(column => ColumnMismatch(s"${column.table}.${column.name}", "the column is NOT NULL without a default, and no Table object maps it"))

  private def unquoted(name: String): String = name.replace("\"", "")
}
