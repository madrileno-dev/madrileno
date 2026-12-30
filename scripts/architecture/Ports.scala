package architecture

import scala.meta.*

object Ports {
  private final case class Declaration(
    name: String,
    isTrait: Boolean,
    signature: List[String],
    mentions: List[String])

  def explanations(
    modules: List[Module],
    files: List[ParsedFile],
    ownership: Ownership,
    rootPackage: String
  ): Map[(String, String, String), Explanation] = {
    val ports =
      modules.map(module => module.id -> askedFor(module, files.filter(file => ownership.ownerOf(file.pkg) == Owner.Module(module.id)))).toMap
    val implemented = for {
      implementation <- ReferenceExtractor.implementations(files, ownership, rootPackage)
      port           <- ports.getOrElse(implementation.to, Nil) if port.name == implementation.parent
    } yield implementation -> port
    val signatures = implemented.flatMap((by, port) => port.signature.map(name => (by.from, by.to, name) -> Explanation.Signature))
    signatures.toMap ++ implemented.map((by, _) => (by.from, by.to, by.symbol) -> Explanation.Port)
  }

  private def askedFor(module: Module, files: List[ParsedFile]): List[Declaration] = {
    val declared = files.flatMap(declarations)
    val members  = module.consumes.flatMap(member => ExplainedReferences.identifiers(member.tpe)).toSet
    val asked    = members ++ declared.filter(declaration => members(declaration.name)).flatMap(_.mentions)
    declared.filter(declaration => declaration.isTrait && asked(declaration.name))
  }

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
