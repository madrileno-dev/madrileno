package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] final case class EnumColumn(
  table: String,
  column: String,
  enumName: String,
  cases: Set[String],
  finding: SourceFinding) {
  def mismatch(allowed: Option[Set[String]]): Option[SourceFinding] = {
    val problem = allowed match {
      case None         => Some(s"no CHECK lists the cases of $enumName: ${listed(cases)}")
      case Some(values) =>
        val problems = List("rejects" -> (cases -- values), "still allows" -> (values -- cases)).collect {
          case (verb, names) if names.nonEmpty => s"$verb ${listed(names)}"
        }
        Option.when(problems.nonEmpty)(s"the CHECK for $enumName ${problems.mkString(" and ")}")
    }
    problem.map(text => finding.copy(text = s"$table.$column: $text"))
  }

  private def listed(names: Set[String]): String = names.toList.sorted.mkString(", ")
}

private[sourcechecks] object PersistedEnums {
  private final case class EnumCases(
    name: String,
    pkg: String,
    cases: Set[String])

  def in(sources: List[ParsedSource]): Either[String, List[EnumColumn]] = {
    val enums =
      sources.flatMap(source => source.tree.collect { case defn: Defn.Enum => EnumCases(defn.name.value, packageOf(source), casesOf(defn)) })
    val columns = sources.flatMap(source => enumColumns(source, enums))
    columns.collectFirst { case Left(error) => error }.toLeft(columns.collect { case Right(column) => column })
  }

  def allowedBy(constraint: String): Set[String] =
    if (constraint.contains(" = ANY ") || constraint.contains(" = '"))
      """'((?:[^']|'')*)'::""".r.findAllMatchIn(constraint).map(_.group(1).replace("''", "'")).toSet
    else Set.empty

  private def enumColumns(source: ParsedSource, enums: List[EnumCases]): List[Either[String, EnumColumn]] =
    source.tree.collect { case table: Defn.Object => tableNameOf(table).toList.flatMap(columnsOf(source, table, _, enums)) }.flatten

  private def columnsOf(
    source: ParsedSource,
    table: Defn.Object,
    tableName: String,
    enums: List[EnumCases]
  ): List[Either[String, EnumColumn]] =
    table.collect { case column @ Term.Apply.After_4_6_0(Term.Name("column"), Term.ArgClause(Lit.String(name) :: codec :: Nil, _)) =>
      enumIn(codec).map { enumName =>
        val finding = SourceFinding.at(source, column, column.pos.startLine + 1, enumName)
        resolve(enumName, source, enums)
          .map(found => EnumColumn(tableName, name, enumName, found.cases, finding))
          .toRight(s"${finding.path}:${finding.line} can't tell which enum $enumName is")
      }
    }.flatten

  private def tableNameOf(table: Defn.Object): Option[String] =
    table.templ.inits
      .collectFirst {
        case init if init.tpe.syntax.startsWith("Table[") => init.argClauses.flatMap(_.values).collectFirst { case Lit.String(name) => name }
      }
      .flatten
      .map(_.stripPrefix("\"").stripSuffix("\""))

  private def enumIn(codec: Term): Option[String] =
    codec.collect { case Term.ApplyType.After_4_6_0(Term.Select(_, Term.Name("asEnum")), Type.ArgClause(tpe :: Nil)) =>
      tpe.syntax.split('.').last
    }.headOption

  private def resolve(
    name: String,
    source: ParsedSource,
    enums: List[EnumCases]
  ): Option[EnumCases] = enums.filter(_.name == name) match {
    case single :: Nil => Some(single)
    case several       =>
      val visible = importedPackages(source, name) + packageOf(source)
      Some(several.filter(found => visible(found.pkg))).collect { case single :: Nil => single }
  }

  private def importedPackages(source: ParsedSource, name: String): Set[String] = source.tree.collect {
    case importer: Importer if importer.importees.exists {
          case Importee.Name(imported) => imported.value == name
          case _: Importee.Wildcard    => true
          case _                       => false
        } =>
      importer.ref.syntax
  }.toSet

  private def packageOf(source: ParsedSource): String = source.tree.collect { case pkg: Pkg => pkg.ref.syntax }.mkString(".")

  private def casesOf(defn: Defn.Enum): Set[String] = defn.templ.body.stats.flatMap {
    case single: Defn.EnumCase          => List(single.name.value)
    case several: Defn.RepeatedEnumCase => several.cases.map(_.value)
    case _                              => Nil
  }.toSet
}
