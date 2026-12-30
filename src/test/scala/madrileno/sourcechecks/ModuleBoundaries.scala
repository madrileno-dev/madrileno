package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object ModuleBoundaries {
  private val Platform    = "utils"
  private val Composition = "main"
  private val Shared      = Set("domain", "services", "repositories", "gateways")

  def modules(sources: List[ParsedSource], rootPackage: String): Set[List[String]] = {
    val root = rootPackage.split('.').toList
    sources.collect {
      case source if declaresModule(source) && ImportedNames.packageOf(source).startsWith(root) => ImportedNames.packageOf(source).drop(root.size)
    }.toSet - List(Composition)
  }

  def platformReachingUp(imports: List[ProjectImport], contracts: Set[String]): List[SourceFinding] =
    imports.collect {
      case found if owner(found.from).contains(Platform) && !owner(found.target).contains(Platform) && !contracts.exists(names(found.target, _)) =>
        found.finding
    }

  def compositionUsedOutside(imports: List[ProjectImport]): List[SourceFinding] =
    imports.collect {
      case found if owner(found.target).contains(Composition) && !owner(found.from).exists(Set(Platform, Composition)) => found.finding
    }

  def layersReachingModuleRoot(imports: List[ProjectImport]): List[SourceFinding] =
    imports.collect {
      case ProjectImport(from :: _ :: _, target :: name :: _, finding) if from == target && !Set(Platform, Composition)(from) && !isPackage(name) =>
        finding
    }

  def unusedContracts(imports: List[ProjectImport], contracts: Set[String]): Set[String] =
    contracts.filterNot(contract => imports.exists(found => owner(found.from).contains(Platform) && names(found.target, contract)))

  def ownedByAnotherModule(
    imports: List[ProjectImport],
    modules: Set[List[String]],
    published: Set[String]
  ): List[SourceFinding] =
    imports.collect { case found if keptByAnotherModule(found, modules) && !published.exists(names(found.target, _)) => found.finding }

  def unusedPublications(
    imports: List[ProjectImport],
    modules: Set[List[String]],
    published: Set[String]
  ): Set[String] =
    published.filterNot(name => imports.exists(found => keptByAnotherModule(found, modules) && names(found.target, name)))

  private def keptByAnotherModule(found: ProjectImport, modules: Set[List[String]]): Boolean =
    !owner(found.from).exists(Set(Platform, Composition)) && moduleOf(found.target, modules).exists { module =>
      !owner(module).contains(Platform) && !moduleOf(found.from, modules).contains(module) &&
      found.target.drop(module.size).headOption.exists(layer => isPackage(layer) && !Shared(layer))
    }

  private def moduleOf(path: List[String], modules: Set[List[String]]): Option[List[String]] = modules.filter(path.startsWith(_)).maxByOption(_.size)

  private def declaresModule(source: ParsedSource): Boolean =
    source.tree.collect { case defn: Defn.Trait if defn.name.value.endsWith("Module") && !defn.mods.exists(_.is[Mod.Sealed]) => defn }.nonEmpty

  private def owner(path: List[String]): Option[String] = path.headOption

  private def names(target: List[String], contract: String): Boolean = target.startsWith(contract.split('.').toList)

  private def isPackage(name: String): Boolean = name.head.isLower && name != "given"
}
