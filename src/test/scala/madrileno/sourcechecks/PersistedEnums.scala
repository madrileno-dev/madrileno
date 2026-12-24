package madrileno.sourcechecks

import cats.syntax.all.*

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

private[sourcechecks] final case class EnumColumns(readable: List[EnumColumn], unreadable: List[SourceFinding])

private[sourcechecks] object PersistedEnums {
  private final case class EnumCases(path: List[String], cases: Set[String])

  def in(sources: List[ParsedSource]): EnumColumns = {
    val enums = sources.flatMap { source =>
      source.tree.collect { case defn: Defn.Enum => EnumCases(packageOf(source) ++ enclosingObjects(defn) :+ defn.name.value, casesOf(defn)) }
    }
    val (unreadable, readable) =
      sources
        .flatMap(source => source.tree.collect { case call @ Term.Select(_, Term.Name("asEnum")) => columnOf(call, source, enums) })
        .partitionMap(identity)
    EnumColumns(readable, unreadable)
  }

  def allowedBy(constraint: String): Set[String] =
    if (constraint.contains(" = ANY ") || constraint.contains(" = '"))
      """'((?:[^']|'')*)'::""".r.findAllMatchIn(constraint).map(_.group(1).replace("''", "'")).toSet
    else Set.empty

  private def columnOf(
    call: Term.Select,
    source: ParsedSource,
    enums: List[EnumCases]
  ): Either[SourceFinding, EnumColumn] = {
    def finding(text: String) = SourceFinding.at(source, call, call.pos.startLine + 1, text)

    val outer    = Trees.ancestors(call)
    val table    = outer.collectFirst { case TableNamed(name) => name }
    val column   = outer.collectFirst { case ColumnNamed(name) => name }
    val enumPath = call.parent.collect { case Term.ApplyType.After_4_6_0(`call`, Type.ArgClause(tpe :: Nil)) => segments(tpe) }

    (table, column, enumPath).tupled
      .toRight(finding("asEnum outside a column(\"<name>\", text.asEnum[X]) of a Table object: no constraint can be found for it"))
      .flatMap { case (tableName, name, written) =>
        val enumName = written.mkString(".")
        resolve(written, source, enums)
          .map(found => EnumColumn(tableName, name, enumName, found.cases, finding(enumName)))
          .toRight(finding(s"$tableName.$name: can't tell which enum in src/main $enumName is"))
      }
  }

  private object ColumnNamed {
    def unapply(tree: Tree): Option[String] = tree match {
      case Term.Apply.After_4_6_0(Term.Name("column"), Term.ArgClause(Lit.String(name) :: _, _)) => Some(name)
      case _                                                                                     => None
    }
  }

  private object TableNamed {
    def unapply(tree: Tree): Option[String] = tree match {
      case defn: Defn.Object => nameIn(defn.templ)
      case defn: Defn.Class  => nameIn(defn.templ)
      case _                 => None
    }

    private def nameIn(template: Template): Option[String] =
      template.inits
        .filter(init => segments(init.tpe).lastOption.exists(_.endsWith("Table")))
        .flatMap(_.argClauses.flatMap(_.values))
        .collectFirst { case Lit.String(name) => name.replace("\"", "").stripPrefix("public.") }
  }

  private def resolve(
    written: List[String],
    source: ParsedSource,
    enums: List[EnumCases]
  ): Option[EnumCases] = {
    val imported = source.tree.collect { case importer: Importer => importer.importees.map(segments(importer.ref) -> _) }.flatten
    val explicit = imported.collect {
      case (owner, Importee.Name(name)) if name.value == written.head               => owner ++ written
      case (owner, Importee.Rename(name, renamed)) if renamed.value == written.head => (owner :+ name.value) ++ written.tail
    }
    val wildcard = imported.collect { case (owner, _: Importee.Wildcard) => owner ++ written }

    val candidates = if (explicit.nonEmpty) List(explicit) else List(wildcard, List(packageOf(source) ++ written), List(written))
    candidates
      .map(paths => enums.filter(found => paths.exists(found.path.endsWith(_))))
      .find(_.nonEmpty)
      .collect { case single :: Nil => single }
  }

  private def segments(tree: Tree): List[String] = tree match {
    case applied: Type.Apply => segments(applied.tpe)
    case other               => other.syntax.split('.').toList
  }

  private def packageOf(source: ParsedSource): List[String] = source.tree.collect { case pkg: Pkg => segments(pkg.ref) }.flatten

  private def enclosingObjects(tree: Tree): List[String] = Trees.ancestors(tree).collect { case defn: Defn.Object => defn.name.value }.reverse

  private def casesOf(defn: Defn.Enum): Set[String] = defn.templ.body.stats.flatMap {
    case single: Defn.EnumCase          => List(single.name.value)
    case several: Defn.RepeatedEnumCase => several.cases.map(_.value)
    case _                              => Nil
  }.toSet
}
