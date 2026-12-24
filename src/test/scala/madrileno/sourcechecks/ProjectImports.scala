package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] final case class ImportedName(path: List[String], finding: SourceFinding)

private[sourcechecks] object ImportedNames {
  def in(source: ParsedSource): List[ImportedName] =
    source.tree.collect { case importer: Importer =>
      val qualifier = importer.ref.syntax.split('.').toList
      importer.importees.flatMap(importedName).map(qualifier :+ _).map { path =>
        val finding = SourceFinding.at(source, importer, importer.pos.startLine + 1, path.mkString("."))
        ImportedName(path, if (finding.member.isEmpty) finding.copy(member = "imports") else finding)
      }
    }.flatten

  def packageOf(source: ParsedSource): List[String] =
    source.tree.collect { case pkg: Pkg => pkg.ref.syntax.split('.').toList }.flatten

  private def importedName(importee: Importee): Option[String] = importee match {
    case Importee.Name(name)      => Some(name.value)
    case Importee.Rename(name, _) => Some(name.value)
    case _: Importee.Wildcard     => Some("*")
    case _: Importee.Given        => Some("given")
    case _: Importee.GivenAll     => Some("given")
    case _                        => None
  }
}

private[sourcechecks] final case class ProjectImport(
  from: List[String],
  target: List[String],
  finding: SourceFinding)

private[sourcechecks] object ProjectImports {
  def in(source: ParsedSource, rootPackage: String): List[ProjectImport] = {
    val root = rootPackage.split('.').toList
    val from = ImportedNames.packageOf(source)
    if (!from.startsWith(root)) Nil
    else
      ImportedNames.in(source).collect {
        case ImportedName(path, finding) if path.startsWith(root) => ProjectImport(from.drop(root.size), path.drop(root.size), finding)
      }
  }
}
