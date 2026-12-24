package madrileno.sourcechecks

private[sourcechecks] final case class Operation(method: String, path: List[String]) {
  def name: String = s"$method ${path.mkString("/", "/", "")}"
}

private[sourcechecks] final case class GeneratedContract(operations: List[Operation], errorCodes: Set[String])

private[sourcechecks] object GeneratedContract {
  private val Path      = """ {2}"?(/[^\s"]*)"?:""".r
  private val Method    = """ {4}(get|post|put|patch|delete|head|options):""".r
  private val Variable  = """\{[^}]+}""".r
  private val ErrorCode = """result:([A-Za-z0-9._~-]+)""".r

  def parse(openApi: String): GeneratedContract = {
    val paths      = openApi.linesIterator.dropWhile(_ != "paths:").drop(1).takeWhile(line => line.isBlank || line.startsWith(" "))
    val operations = paths
      .foldLeft((List.empty[String], List.empty[Operation])) {
        case ((_, found), Path(path))        => (segments(path), found)
        case ((path, found), Method(method)) => (path, Operation(method.toUpperCase, path) :: found)
        case (state, _)                      => state
      }
      ._2
      .reverse
    GeneratedContract(operations, ErrorCode.findAllMatchIn(openApi).map(_.group(1)).toSet)
  }

  private def segments(path: String): List[String] =
    path.split('/').toList.filter(_.nonEmpty).map(segment => Variable.replaceAllIn(segment, RouterSources.Parameter))
}
