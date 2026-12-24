package madrileno.sourcechecks

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.{Assertion, EitherValues}

class ModuleBoundariesSpec extends AnyWordSpec with Matchers with EitherValues {

  // Type → why the platform may name it.
  private val platformContracts: Map[String, String] = Map(
    "auth.domain.AuthContext" -> "the route providers hand it to every authenticated route, and each project adds its own fields to it"
  )

  private val exemptions: List[Exemption] = List()

  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")

  private lazy val imports: List[ProjectImport] = ProjectSources.main.value.flatMap(ProjectImports.in(_, rootPackage))

  private lazy val reachingUp    = ModuleBoundaries.platformReachingUp(imports, platformContracts.keySet)
  private lazy val outsideMain   = ModuleBoundaries.compositionUsedOutside(imports)
  private lazy val fromTheLayers = ModuleBoundaries.layersReachingModuleRoot(imports)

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
  }

  "Module boundaries" should {
    "have no exemption left that covers nothing" in {
      SourceFinding.stale(reachingUp ++ outsideMain ++ fromTheLayers, exemptions) shouldBe empty
    }
  }
}
