package madrileno.sourcechecks

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.{Assertion, EitherValues}

class ModuleBoundariesSpec extends AnyWordSpec with Matchers with EitherValues {

  private val platformContracts: Map[String, String] = Map(
    "user.domain.AuthContext" -> "the route providers hand it to every authenticated route, and each project adds its own fields to it"
  )

  private val published: Map[String, String] = Map()

  private val exemptions: List[Exemption] = List()

  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")

  private lazy val imports: List[ProjectImport] = ProjectSources.main.value.flatMap(ProjectImports.in(_, rootPackage))
  private lazy val modules: Set[List[String]]   = ModuleBoundaries.modules(ProjectSources.main.value, rootPackage)

  private lazy val reachingUp    = ModuleBoundaries.platformReachingUp(imports, platformContracts.keySet)
  private lazy val outsideMain   = ModuleBoundaries.compositionUsedOutside(imports)
  private lazy val fromTheLayers = ModuleBoundaries.layersReachingModuleRoot(imports)
  private lazy val ownedByOthers = ModuleBoundaries.ownedByAnotherModule(imports, modules, published.keySet)

  private val exempting = List(
    """An import that has to stay goes in the exemptions of ModuleBoundariesSpec, as Exemption("<path>",""",
    """"<member, as printed after in>", "<why it crosses the boundary>")."""
  )

  private def check(
    heading: String,
    found: List[SourceFinding],
    advice: String*
  ): Assertion = {
    val crossing = SourceFinding.unexempted(found, exemptions)
    if (crossing.isEmpty) succeed else fail(SourceFinding.report(heading, crossing, advice.toList ++ exempting))
  }

  "The platform, utils" should {
    "import no module and nothing from main" in {
      check("utils imports from a module or from main", reachingUp, "Move what the platform needs into utils, or have the module pass it in.")
    }

    "have no contract left that it does not use" in {
      ModuleBoundaries.unusedContracts(imports, platformContracts.keySet) shouldBe empty
    }
  }

  "Modules" should {
    "import nothing from main" in {
      check(
        "modules import from main",
        outsideMain,
        "main composes the modules, so nothing depends on it. Configuration that modules share goes in utils.config."
      )
    }

    "not import from their own root package into their layers" in {
      check(
        "layers import from the package of their module trait",
        fromTheLayers,
        "The module trait wires the layers, so they don't know its package. Declare the type in the layer that uses it."
      )
    }

    "import only the domain, services, repositories and gateways of another module" in {
      check(
        "modules import what another module keeps to itself",
        ownedByOthers,
        "A module's DTOs and rejections are its own, in routers or in any other package. Define the DTO in the module that answers with it, from the",
        "other module's domain value, and the rejection in the router that gives it, from its own service's result. A rejection that one client handler",
        """treats the same on every endpoint can be shared: add "<module>.<package>.<name>" -> "<which handler>" to published in ModuleBoundariesSpec."""
      )
    }

    "publish nothing that no other module imports" in {
      ModuleBoundaries.unusedPublications(imports, modules, published.keySet) shouldBe empty
    }
  }

  "Module boundaries" should {
    "have no exemption left that covers nothing" in {
      SourceFinding.stale(reachingUp ++ outsideMain ++ fromTheLayers ++ ownedByOthers, exemptions) shouldBe empty
    }
  }
}
