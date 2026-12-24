package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object DomainPurity {
  private val Runtimes  = paths("cats.effect", "fs2", "org.http4s", "pl.iterators.stir", "skunk", "sttp")
  private val Codecs    = paths("io.circe", "pl.iterators.kebs.circe")
  private val JsonValue = paths("io.circe.Json", "io.circe.JsonNumber", "io.circe.JsonObject")

  private val Domain       = "domain"
  private val Platform     = "utils"
  private val PlatformJson = List(Platform, "json")
  private val OtherLayers  = Set("repositories", "routers", "services")

  def breaches(sources: List[ParsedSource], rootPackage: String): List[SourceFinding] = {
    val root    = rootPackage.split('.').toList
    val runners = platformRunners(sources, root)
    sources
      .filter(ImportedNames.packageOf(_).drop(root.size).contains(Domain))
      .flatMap(ImportedNames.in)
      .collect {
        case ImportedName(path, finding) if isLibraryBreach(path) || (path.startsWith(root) && isProjectBreach(path.drop(root.size), runners)) =>
          finding
      }
  }

  private def isLibraryBreach(path: List[String]): Boolean =
    within(path, Runtimes) || (within(path, Codecs) && !within(path, JsonValue))

  private def isProjectBreach(target: List[String], runners: Set[List[String]]): Boolean =
    if (target.contains(Domain)) false
    else if (!target.headOption.contains(Platform)) true
    else
      target.startsWith(PlatformJson) ||
      target.init.exists(OtherLayers) ||
      within(target, runners) ||
      (target.last == "*" && runners.exists(_.startsWith(target.init)))

  private def platformRunners(sources: List[ParsedSource], root: List[String]): Set[List[String]] =
    sources
      .filter(ImportedNames.packageOf(_).startsWith(root :+ Platform))
      .flatMap { source =>
        val runtimeNames = ImportedNames.in(source).map(_.path).filter(within(_, Runtimes)).map(_.last).toSet
        definitions(source).collect {
          case defn if (runtimeNames("*") && !isValue(defn)) || mentions(defn, runtimeNames) =>
            ImportedNames.packageOf(source).drop(root.size) :+ defn.name.value
        }
      }
      .toSet

  private def definitions(source: ParsedSource): List[Defn & Member] = {
    val topLevel = source.tree.collect {
      case defn: (Defn & Member) if Trees.ancestors(defn).collectFirst { case outer: Defn => outer }.isEmpty => defn
    }
    val (objects, types) = topLevel.partition(_.is[Defn.Object])
    types ++ objects.filterNot(companion => types.exists(_.name.value == companion.name.value))
  }

  private def isValue(defn: Defn): Boolean = defn match {
    case _: Defn.Enum        => true
    case defined: Defn.Class => defined.mods.exists(_.is[Mod.Case])
    case defined: Defn.Type  => defined.mods.exists(_.is[Mod.Opaque])
    case _                   => false
  }

  private def mentions(body: Tree, names: Set[String]): Boolean =
    body.collect { case name: Name if names(name.value) => name }.nonEmpty

  private def within(path: List[String], prefixes: Set[List[String]]): Boolean = prefixes.exists(path.startsWith(_))

  private def paths(names: String*): Set[List[String]] = names.map(_.split('.').toList).toSet
}
