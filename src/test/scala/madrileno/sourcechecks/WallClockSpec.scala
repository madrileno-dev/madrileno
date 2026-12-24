package madrileno.sourcechecks

import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class WallClockSpec extends AnyWordSpec with Matchers with EitherValues {

  private val exemptions: List[Exemption] = List()

  private lazy val found: List[SourceFinding] = ProjectSources.main.value.flatMap(WallClockFinder.in)

  private val advice = List(
    "Take a Clock[IO] and read Clock[IO].realTimeInstant, or IO.monotonic to measure how long something took; pass the Instant on",
    "to domain and repository code. A test can then set the time. A read that has to stay goes in the exemptions of WallClockSpec, as",
    """Exemption("<path>", "<member, as printed after in>", "<why it reads the system clock>")."""
  )

  "Scala sources in src/main" should {
    "read the time from a Clock[IO], not from the system" in {
      val reads = SourceFinding.unexempted(found, exemptions)
      if (reads.isEmpty) succeed else fail(SourceFinding.report("the system clock is read directly", reads, advice))
    }

    "have no exemption left that covers nothing" in {
      SourceFinding.stale(found, exemptions) shouldBe empty
    }
  }

  "WallClockFinder" should {
    def in(source: String) = ProjectSources.parse("R.scala", source).map(WallClockFinder.in(_).map(read => (read.line, read.member, read.text)))

    "find reads of the system clock, called or passed on" in {
      in("""object R {
           |  def f(at: Instant = Instant.now()) = at
           |  val g = LocalDate.now(zone)
           |  def h = List(1).map(_ => System.currentTimeMillis)
           |  def i = Instant.now(Clock.systemUTC())
           |  def j = java.time.Instant.now()
           |}""".stripMargin) shouldBe Right(
        List(
          (2, "R.f", "Instant.now"),
          (3, "R.g", "LocalDate.now"),
          (4, "R.h", "System.currentTimeMillis"),
          (5, "R.i", "Instant.now"),
          (5, "R.i", "Clock.systemUTC"),
          (6, "R.j", "Instant.now")
        )
      )
    }

    "find reads that are imported, renamed or older than java.time" in {
      in("""import java.time.Instant.now
           |import java.time.{Instant as JInstant, LocalDate}
           |object R {
           |  def f = JInstant.now()
           |  def g = new Date()
           |  def h = Calendar.getInstance()
           |  def i = IO.realTimeInstant
           |  def j = Date()
           |}""".stripMargin) shouldBe Right(
        List(
          (1, "imports", "Instant.now"),
          (4, "R.f", "Instant.now"),
          (5, "R.g", "new Date()"),
          (6, "R.h", "Calendar.getInstance"),
          (7, "R.i", "IO.realTimeInstant"),
          (8, "R.j", "new Date()")
        )
      )
    }

    "leave the effect clock and values named now alone" in {
      in("""object R {
           |  def f(now: Instant) = Clock[IO].realTimeInstant.map(_.isAfter(now))
           |  def g = testClock.now
           |  def h = Instant.parse("2026-01-01T00:00:00Z")
           |  def i = Date.from(now)
           |  def j = List(new Date(0L), Date(0L))
           |  def k = IO.monotonic
           |}""".stripMargin) shouldBe Right(Nil)
    }
  }
}
