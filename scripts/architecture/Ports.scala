package architecture

import scala.meta.*

object Ports {
  private final case class Declaration(
    name: String,
    isTrait: Boolean,
    signature: List[String],
    mentions: List[String])

  def wirings(
    wirings: List[Wiring],
    references: List[Reference],
    modules: List[Module],
    files: List[ParsedFile],
    ownership: Ownership
  ): List[Wiring] = {
    val traits = filesOf(modules, files, ownership).view.mapValues(_.flatMap(declarations).filter(_.isTrait).map(_.name).toSet).toMap
    wirings.map {
      case Wiring(member, consumer, Provider.FromModule(provider)) if typeOf(modules, consumer, member).exists { name =>
            traits(consumer)(name) && !references.exists(r => r.from == consumer && r.to == provider && Set(name, "*")(r.symbol))
          } =>
        Wiring(member, consumer, Provider.FromImplementation(provider))
      case wiring => wiring
    }
  }

  def explanations(
    wirings: List[Wiring],
    modules: List[Module],
    files: List[ParsedFile],
    ownership: Ownership,
    rootPackage: String
  ): Map[(String, String, String), Explanation] = {
    val owned       = filesOf(modules, files, ownership)
    val providers   = modules.map(module => module.id -> extendedProviders(owned(module.id))).toMap
    val ports       = modules.map(module => module.id -> askedFor(module, owned(module.id), providers(module.id))).toMap
    val implemented = ReferenceExtractor.implementations(files, ownership, rootPackage)
    val answered    = implementing(implemented, ports)
    val contributed = implementing(implemented, providers)
    val defined     = wirings.collect { case Wiring(member, consumer, Provider.FromImplementation(provider)) =>
      typeOf(modules, consumer, member).map(name => (provider, consumer, name) -> Explanation.Port)
    }.flatten
    val signatures = (answered ++ contributed).flatMap((by, port) => port.signature.map(name => (by.from, by.to, name) -> Explanation.Signature))
    signatures.toMap ++ contributed.map((by, _) => (by.from, by.to, by.symbol) -> Explanation.Signature) ++ defined ++
      answered.map((by, _) => (by.from, by.to, by.symbol) -> Explanation.Port)
  }

  private def implementing(implementations: List[ReferenceExtractor.Implementation], declared: Map[String, List[Declaration]])
    : List[(ReferenceExtractor.Implementation, Declaration)] =
    for {
      implementation <- implementations
      declaration    <- declared.getOrElse(implementation.to, Nil) if declaration.name == implementation.parent
    } yield implementation -> declaration

  private def askedFor(
    module: Module,
    files: List[ParsedFile],
    providers: List[Declaration]
  ): List[Declaration] = {
    val declared = files.flatMap(declarations)
    val members  = (module.consumes.flatMap(member => ExplainedReferences.identifiers(member.tpe)) ++ providers.flatMap(_.signature)).toSet
    val asked    = members ++ declared.filter(declaration => members(declaration.name)).flatMap(_.mentions)
    declared.filter(declaration => declaration.isTrait && asked(declaration.name))
  }

  private def extendedProviders(files: List[ParsedFile]): List[Declaration] = {
    val extended = files.flatMap(Ownership.moduleTraits).flatMap(moduleTrait => Trees.parentNames(moduleTrait.templ)).toSet
    files.flatMap(declarations).filter(declaration => declaration.isTrait && declaration.name.endsWith("Provider") && extended(declaration.name))
  }

  private def typeOf(
    modules: List[Module],
    consumer: String,
    member: String
  ): List[String] =
    modules.filter(_.id == consumer).flatMap(_.consumes).filter(_.name == member).flatMap(m => ExplainedReferences.identifiers(m.tpe))

  private def filesOf(
    modules: List[Module],
    files: List[ParsedFile],
    ownership: Ownership
  ): Map[String, List[ParsedFile]] =
    modules.map(module => module.id -> files.filter(file => ownership.ownerOf(file.pkg) == Owner.Module(module.id))).toMap

  private def declarations(file: ParsedFile): List[Declaration] = file.tree.collect {
    case d: Defn.Trait  => declaration(d.name.value, isTrait = true, d.templ, Nil)
    case d: Defn.Class  => declaration(d.name.value, isTrait = false, d.templ, d.ctor.paramClauses.toList.flatMap(_.values.flatMap(_.decltpe)))
    case d: Defn.Object => declaration(d.name.value, isTrait = false, d.templ, Nil)
  }

  private def declaration(
    name: String,
    isTrait: Boolean,
    template: Template,
    parameters: List[Type]
  ): Declaration = {
    val signature = ExplainedReferences.signatureTypes(template)
    Declaration(name, isTrait, signature, signature ++ ExplainedReferences.typeNames(parameters))
  }
}
