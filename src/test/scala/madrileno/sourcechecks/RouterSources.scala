package madrileno.sourcechecks

import scala.meta.*

private[sourcechecks] final case class DeclaredRoute(
  method: Option[String],
  path: List[String],
  source: String,
  line: Int) {
  def name: String = s"${method.getOrElse("any method")} ${path.mkString("/", "/", "")}"
}

private[sourcechecks] final case class ErrorCall(
  code: Option[String],
  source: String,
  line: Int)

private[sourcechecks] object RouterSources {
  val Parameter: String = "{}"

  private val Methods      = Set("get", "post", "put", "patch", "delete", "head", "options")
  private val PathEnds     = Set("pathEnd", "pathEndOrSingleSlash", "pathSingleSlash")
  private val WholePath    = Set("path", "pathSuffix", "rawPath")
  private val PathMatchers = WholePath ++ Set("pathPrefix", "rawPathPrefix")
  private val CodeFormat   = "[a-z][a-z0-9]*(-[a-z0-9]+)*".r

  private final case class Matched(
    method: Option[String] = None,
    path: List[String] = Nil,
    readsPath: Boolean = false,
    wholePath: Boolean = false) {
    def and(inner: Matched): Matched =
      Matched(inner.method.orElse(method), path ++ inner.path, readsPath || inner.readsPath, wholePath || inner.wholePath)
    def isRoute: Boolean = readsPath && (method.nonEmpty || wholePath)
  }

  private final case class NamedPaths(byName: Map[String, Term])

  def routes(source: ParsedSource): List[DeclaredRoute] = {
    given NamedPaths = namedPaths(source)
    if (defines(source, "path")) Nil else routesIn(source.tree, Matched(), source.path)
  }

  private def namedPaths(source: ParsedSource): NamedPaths = NamedPaths(
    source.tree
      .collect { case Defn.Val(_, List(Pat.Var(name)), _, path @ (_: Lit.String | Term.ApplyInfix.After_4_6_0(_, Term.Name("/"), _, _))) =>
        name.value -> path
      }
      .groupMap(_._1)(_._2)
      .collect { case (name, List(path)) => name -> path }
  )

  def errorCalls(source: ParsedSource): List[ErrorCall] =
    if (defines(source, "error")) Nil
    else
      source.tree.collect {
        case call @ Term.Apply.After_4_6_0(ErrorHelper(), arguments) if arguments.values.sizeIs > 1 =>
          ErrorCall(codeOf(arguments.values), source.path, call.pos.startLine + 1)
      }

  private def defines(source: ParsedSource, function: String): Boolean =
    source.tree.collect { case defn: Defn.Def if defn.name.value == function => defn }.nonEmpty

  private def routesIn(
    tree: Tree,
    outer: Matched,
    source: String
  )(using NamedPaths
  ): List[DeclaredRoute] = {
    def declared(matched: Matched): List[DeclaredRoute] =
      if (matched.isRoute) List(DeclaredRoute(matched.method, matched.path, source, tree.pos.startLine + 1)) else Nil

    tree match {
      case PathDirective(matcher)                  => declared(outer.and(matcher).copy(method = None))
      case Term.Apply.After_4_6_0(directive, body) =>
        alternatives(directive).filterNot(_ == Matched()) match {
          case Nil     => tree.children.flatMap(routesIn(_, outer, source))
          case matched =>
            matched.map(outer.and).flatMap { here =>
              body.values.flatMap(routesIn(_, here, source)) match {
                case Nil    => declared(here)
                case nested => nested
              }
            }
        }
      case _ => tree.children.flatMap(routesIn(_, outer, source))
    }
  }

  private def alternatives(directive: Term)(using NamedPaths): List[Matched] = directive match {
    case Term.ApplyInfix.After_4_6_0(left, Term.Name("&"), _, Term.ArgClause(List(right), _)) =>
      alternatives(left).flatMap(outer => alternatives(right).map(outer.and))
    case Term.ApplyInfix.After_4_6_0(left, Term.Name("|"), _, Term.ArgClause(List(right), _)) =>
      alternatives(left) ++ alternatives(right)
    case Term.Name(name) if Methods(name)  => List(Matched(method = Some(name.toUpperCase)))
    case Term.Name(name) if PathEnds(name) => List(Matched(readsPath = true, wholePath = true))
    case PathDirective(matcher)            => List(matcher)
    case _                                 => List(Matched())
  }

  private def segments(matcher: Term)(using named: NamedPaths): List[String] = matcher match {
    case Term.ApplyInfix.After_4_6_0(left, Term.Name("/"), _, Term.ArgClause(List(right), _)) => segments(left) ++ segments(right)
    case Lit.String(segment)                                                                  => List(segment)
    case Term.Name(name) if named.byName.contains(name) => segments(named.byName(name))(using NamedPaths(named.byName - name))
    case _                                              => List(Parameter)
  }

  private def codeOf(arguments: List[Term]): Option[String] =
    arguments
      .collectFirst { case Term.Assign(Term.Name("typeTag"), value) => value }
      .orElse(arguments.lift(1))
      .collect { case Lit.String(code) if CodeFormat.matches(code) => code }

  private object PathDirective {
    def unapply(tree: Tree)(using NamedPaths): Option[Matched] = tree match {
      case Term.Apply.After_4_6_0(Term.Name(name), Term.ArgClause(List(matcher), _)) if PathMatchers(name) =>
        Some(Matched(path = segments(matcher), readsPath = true, wholePath = WholePath(name)))
      case _ => None
    }
  }

  private object ErrorHelper {
    def unapply(function: Term): Boolean = function match {
      case Term.Name("error")                                => true
      case Term.ApplyType.After_4_6_0(Term.Name("error"), _) => true
      case _                                                 => false
    }
  }
}
