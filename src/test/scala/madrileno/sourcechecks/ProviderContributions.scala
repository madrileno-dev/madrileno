package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] object ProviderContributions {
  private final case class Declared(
    name: String,
    parents: List[String],
    members: List[Stat],
    source: ParsedSource)

  private final case class Member(name: String, params: List[List[String]]) {
    def superCall: String = s"super.$name${params.map(_.mkString("(", ", ", ")")).mkString}"
  }

  def checked(sources: List[ParsedSource]): List[String] =
    contributions(sources).map(
      (
        owner,
        _,
        member
      ) => s"${owner.name}.${member.name}"
    )

  def withoutSuper(sources: List[ParsedSource]): List[SourceFinding] =
    contributions(sources).collect {
      case (owner, stat, member) if !superCalls(stat).contains(member) =>
        SourceFinding(owner.source.path, stat.pos.startLine + 1, s"${owner.name}.${member.name}", s"no ${member.superCall}")
    }

  private def contributions(sources: List[ParsedSource]): List[(Declared, Stat, Member)] = {
    val declared = sources.flatMap(declarations)
    val byName   = declared.groupBy(_.name)

    def ancestors(name: String, seen: Set[String]): Set[String] =
      byName.getOrElse(name, Nil).flatMap(_.parents).toSet.diff(seen).foldLeft(seen)((known, parent) => ancestors(parent, known + parent))

    for {
      owner <- declared
      if !isProvider(owner.name)
      provided = ancestors(owner.name, Set.empty).filter(isProvider).flatMap(byName.getOrElse(_, Nil)).flatMap(_.members).flatMap(memberOf)
      stat   <- owner.members
      member <- memberOf(stat)
      if provided.exists(p => p.name == member.name && p.params.map(_.size) == member.params.map(_.size))
    } yield (owner, stat, member)
  }

  private def isProvider(name: String): Boolean = name.endsWith("Provider")

  private def declarations(source: ParsedSource): List[Declared] = source.tree.collect {
    case defn: Defn.Trait => Declared(defn.name.value, parentsOf(defn.templ), defn.templ.body.stats, source)
    case defn: Defn.Class => Declared(defn.name.value, parentsOf(defn.templ), defn.templ.body.stats, source)
  }

  private def parentsOf(template: Template): List[String] = template.inits.map(_.tpe).flatMap {
    case Type.Name(name)                           => Some(name)
    case Type.Select(_, name)                      => Some(name.value)
    case Type.Apply.After_4_6_0(tpe: Type.Name, _) => Some(tpe.value)
    case _                                         => None
  }

  private def memberOf(stat: Stat): Option[Member] = stat match {
    case defn: Defn.Def => Some(Member(defn.name.value, paramsOf(defn.paramClauseGroups)))
    case decl: Decl.Def => Some(Member(decl.name.value, paramsOf(decl.paramClauseGroups)))
    case defn: Defn.Val => defn.pats.collectFirst { case Pat.Var(name) => Member(name.value, Nil) }
    case _              => None
  }

  private def paramsOf(groups: List[scala.meta.Member.ParamClauseGroup]): List[List[String]] =
    groups.flatMap(_.paramClauses).filter(_.mod.isEmpty).map(_.values.map(_.name.value))

  private def superCalls(stat: Stat): List[Member] = stat.collect { case call @ Term.Select(Term.Super(_, Name.Anonymous()), name) =>
    Member(name.value, argumentsOf(call))
  }

  private def argumentsOf(call: Term): List[List[String]] = call.parent match {
    case Some(apply: Term.Apply) if apply.fun eq call => apply.argClause.values.map(_.syntax) :: argumentsOf(apply)
    case _                                            => Nil
  }
}
