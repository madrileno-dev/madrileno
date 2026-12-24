package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object WallClockFinder {
  private val JavaTime =
    Set("Instant", "LocalDate", "LocalDateTime", "LocalTime", "OffsetDateTime", "OffsetTime", "Year", "YearMonth", "ZonedDateTime")

  private val Others = Map(
    "Calendar" -> Set("getInstance"),
    "Clock"    -> Set("system", "systemDefaultZone", "systemUTC", "tickMillis", "tickMinutes", "tickSeconds"),
    "IO"       -> Set("realTime", "realTimeInstant"),
    "System"   -> Set("currentTimeMillis", "nanoTime")
  )

  def in(source: ParsedSource): List[SourceFinding] = {
    val renamed = source.tree.collect { case Importee.Rename(name, alias) => alias.value -> name.value }.toMap

    def original(written: Tree): String = renamed.getOrElse(lastName(written), lastName(written))

    def finding(tree: Tree, text: String): SourceFinding = SourceFinding.at(source, tree, tree.pos.startLine + 1, text)

    def read(
      tree: Tree,
      owner: Tree,
      method: String
    ): List[SourceFinding] = {
      val name = original(owner)
      if (readsTheClock(name, method)) List(finding(tree, s"$name.$method")) else Nil
    }

    source.tree.collect {
      case call @ Term.Select(owner, Term.Name(method))                                                        => read(call, owner, method)
      case create @ Term.New(init) if original(init.tpe) == "Date" && init.argClauses.forall(_.values.isEmpty) => List(finding(create, "new Date()"))
      case create @ Term.Apply.After_4_6_0(owner, arguments) if arguments.values.isEmpty && original(owner) == "Date" =>
        List(finding(create, "new Date()"))
      case importer: Importer =>
        importer.importees
          .collect {
            case Importee.Name(name)      => name.value
            case Importee.Rename(name, _) => name.value
          }
          .flatMap(read(importer, importer.ref, _))
          .map(found => if (found.member.isEmpty) found.copy(member = "imports") else found)
    }.flatten
  }

  private def readsTheClock(owner: String, method: String): Boolean =
    (method == "now" && JavaTime(owner)) || Others.get(owner).exists(_(method))

  private def lastName(tree: Tree): String = tree match {
    case Term.Name(name)                 => name
    case Term.Select(_, Term.Name(name)) => name
    case Type.Name(name)                 => name
    case Type.Select(_, Type.Name(name)) => name
    case _                               => ""
  }
}
