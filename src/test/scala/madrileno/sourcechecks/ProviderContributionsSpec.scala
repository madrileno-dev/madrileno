package madrileno.sourcechecks

import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ProviderContributionsSpec extends AnyWordSpec with Matchers with EitherValues {

  private val exemptions: List[Exemption] = List()

  private lazy val sources = ProjectSources.main.value
  private lazy val found   = ProviderContributions.withoutSuper(sources)

  private val advice = List(
    "Every module's contribution goes through this chain: without the call, the routes, tasks or subscriptions of the modules",
    "mixed in earlier are dropped, and it still compiles. Start from the call shown and add to it (super.route ~ router.routes).",
    "A member that should replace the others goes in the exemptions of ProviderContributionsSpec, as",
    """Exemption("<path>", "<member, as printed after in>", "<why it drops the other modules' contributions>")."""
  )

  "Members that contribute to a *Provider" should {
    "be found" in {
      ProviderContributions.checked(sources) should contain allOf ("UserModule.route", "ApplicationLoader.oneTimeTasks")
    }

    "call the same member of super" in {
      val dropping = SourceFinding.unexempted(found, exemptions)
      if (dropping.isEmpty) succeed else fail(SourceFinding.report("contributions that drop those of other modules", dropping, advice))
    }

    "have no exemption left that covers nothing" in {
      SourceFinding.stale(found, exemptions) shouldBe empty
    }
  }

  "ProviderContributions" should {
    val providers =
      """trait RouteProvider { def route: Route }
        |trait AuthRouteProvider { def route(auth: Auth): Route }
        |trait TaskProvider { def tasks: List[Task] = Nil }
        |trait ApplicationRouteProvider extends RouteProvider with AuthRouteProvider {
        |  override def route: Route = reject
        |  override def route(auth: Auth): Route = reject
        |}
        |""".stripMargin

    def droppedIn(module: String): Either[String, List[(String, String)]] =
      ProjectSources.parse("R.scala", providers + module).map(source => ProviderContributions.withoutSuper(List(source)).map(f => f.member -> f.text))

    "accept a super call anywhere in the body, and members no provider declares" in {
      droppedIn("""trait ShopModule extends RouteProvider with AuthRouteProvider with TaskProvider {
                  |  override abstract def route: Route = { val before = super.route; before ~ shop }
                  |  override abstract def route(auth: Auth): Route = logged(super.route(auth) ~ shop(auth))
                  |  override def tasks: List[Task] = super.tasks :+ cleanup
                  |  def adminRoute: Route = admin
                  |  def route(auth: Auth, path: String): Route = shop
                  |}""".stripMargin) shouldBe Right(Nil)
    }

    "accept a class that implements an interface with such a name, where super has nothing to call" in {
      droppedIn("""trait PaymentProvider { def charge(amount: Int): Boolean }
                  |class StripePayments extends PaymentProvider with Logging {
                  |  override def charge(amount: Int): Boolean = true
                  |}""".stripMargin) shouldBe Right(Nil)
    }

    "find a missing call in a trait, a class and a val, through intermediate traits" in {
      droppedIn("""trait ShopRoutes extends RouteProvider
                  |trait ShopModule extends ShopRoutes { override def route: Route = shop }
                  |class Loader extends TaskProvider { override val tasks: List[Task] = List(cleanup) }""".stripMargin) shouldBe
        Right(List("ShopModule.route" -> "no super.route", "Loader.tasks" -> "no super.tasks"))
    }

    "find a call of another overload, of other arguments or of a chosen parent" in {
      droppedIn("""trait AModule extends AuthRouteProvider { override abstract def route(auth: Auth): Route = super.route ~ a }
                  |trait BModule extends AuthRouteProvider { override abstract def route(auth: Auth): Route = super.route(guest) ~ b }
                  |trait CModule extends TaskProvider { override def tasks: List[Task] = super[TaskProvider].tasks :+ c }""".stripMargin) shouldBe
        Right(List("AModule.route" -> "no super.route(auth)", "BModule.route" -> "no super.route(auth)", "CModule.tasks" -> "no super.tasks"))
    }
  }
}
