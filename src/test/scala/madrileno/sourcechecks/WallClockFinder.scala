package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object WallClockFinder {
  private val JavaTime =
    Set("Instant", "LocalDate", "LocalDateTime", "LocalTime", "OffsetDateTime", "OffsetTime", "Year", "YearMonth", "ZonedDateTime")

  private val Others =
    Set("Clock" -> "system", "Clock" -> "systemDefaultZone", "Clock" -> "systemUTC", "System" -> "currentTimeMillis", "System" -> "nanoTime")

  def in(source: ParsedSource): List[SourceFinding] = source.tree.collect { case read @ Term.Select(owner, Term.Name(method)) =>
    nameOf(owner).filter(name => (method == "now" && JavaTime(name)) || Others(name -> method)).map { name =>
      SourceFinding.at(source, read, read.pos.startLine + 1, s"$name.$method")
    }
  }.flatten

  private def nameOf(owner: Term): Option[String] = owner match {
    case Term.Name(name)                 => Some(name)
    case Term.Select(_, Term.Name(name)) => Some(name)
    case _                               => None
  }
}
