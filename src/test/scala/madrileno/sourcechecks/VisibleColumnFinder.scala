package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object VisibleColumnFinder {
  def in(source: ParsedSource, hidden: String => Boolean): List[SourceFinding] =
    source.tree.collect { case call @ Term.Apply.After_4_6_0(Term.Name("column"), arguments) =>
      arguments.values match {
        case List(Lit.String(name), codec) if hidden(name) && !redacted(codec) =>
          List(SourceFinding.at(source, call, call.pos.startLine + 1, name))
        case _ => Nil
      }
    }.flatten

  private def redacted(codec: Tree): Boolean = codec.collect { case name @ Term.Name("redacted") => name }.nonEmpty
}
