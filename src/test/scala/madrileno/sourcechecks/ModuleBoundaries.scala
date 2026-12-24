package madrileno.sourcechecks

private[sourcechecks] object ModuleBoundaries {
  private val Platform    = "utils"
  private val Composition = "main"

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

  private def owner(path: List[String]): Option[String] = path.headOption

  private def names(target: List[String], contract: String): Boolean = target.startsWith(contract.split('.').toList)

  private def isPackage(name: String): Boolean = name.head.isLower && name != "given"
}
