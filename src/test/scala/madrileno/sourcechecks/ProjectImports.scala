package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] final case class ProjectImport(
  from: List[String],
  target: List[String],
  finding: SourceFinding)

private[sourcechecks] object ProjectImports {
  def in(source: ParsedSource, rootPackage: String): List[ProjectImport] = {
    val root = rootPackage.split('.').toList
    val from = source.tree.collect { case pkg: Pkg => pkg.ref.syntax.split('.').toList }.flatten
    if (!from.startsWith(root)) Nil
    else
      source.tree.collect { case importer: Importer =>
        val qualifier = importer.ref.syntax.split('.').toList
        importer.importees.flatMap(importedName).map(qualifier :+ _).filter(_.startsWith(root)).map { path =>
          val finding = SourceFinding.at(source, importer, importer.pos.startLine + 1, path.mkString("."))
          ProjectImport(from.drop(root.size), path.drop(root.size), if (finding.member.isEmpty) finding.copy(member = "imports") else finding)
        }
      }.flatten
  }

  private def importedName(importee: Importee): Option[String] = importee match {
    case Importee.Name(name)      => Some(name.value)
    case Importee.Rename(name, _) => Some(name.value)
    case _: Importee.Wildcard     => Some("*")
    case _: Importee.Given        => Some("given")
    case _: Importee.GivenAll     => Some("given")
    case _                        => None
  }
}
