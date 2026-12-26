package madrileno.sourcechecks

import madrileno.utils.observability.Masking
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class MaskedColumnsSpec extends AnyWordSpec with Matchers with EitherValues {

  private val exemptions: List[Exemption] = List(
    Exemption("src/main/scala/madrileno/utils/featureflag/repositories/FeatureFlagRepository.scala", "FeatureFlagRowTable.key", "the name of a flag")
  )

  private lazy val found: List[SourceFinding] = ProjectSources.main.value.flatMap(VisibleColumnFinder.in(_, Masking.default.hides(_)))

  private val advice = List(
    "Add .redacted to the codec, before .opt: without it the column's values show up in SQL errors and on spans.",
    "A column that holds neither a secret nor personal data goes in the exemptions of MaskedColumnsSpec,",
    """as Exemption("<path>", "<member, as printed after in>", "<what it holds>")."""
  )

  "Table objects in src/main" should {
    "mask the columns whose name says they hold a secret or personal data" in {
      val visible = SourceFinding.unexempted(found, exemptions)
      if (visible.isEmpty) succeed else fail(SourceFinding.report("columns with secrets or personal data are not masked", visible, advice))
    }

    "have no exemption left that covers nothing" in {
      SourceFinding.stale(found, exemptions) shouldBe empty
    }
  }

  "VisibleColumnFinder" should {
    "find columns to hide that are declared without .redacted" in {
      ProjectSources
        .parse(
          "R.scala",
          """object T extends Table[R]("t") {
            |  val id = column("id", uuid)
            |  val email = column("email", text.as[Email].opt)
            |  val masked = column("email", text.as[Email].redacted.opt)
            |  val fullName: Column[String] = column("full_name", text)
            |}""".stripMargin
        )
        .map(VisibleColumnFinder.in(_, Set("email", "full_name")).map(column => (column.line, column.member, column.text))) shouldBe Right(
        List((3, "T.email", "email"), (5, "T.fullName", "full_name"))
      )
    }
  }
}
