package madrileno.sourcechecks

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import io.swagger.v3.core.util.Yaml
import io.swagger.v3.oas.models.OpenAPI
import org.yaml.snakeyaml.LoaderOptions

import scala.jdk.CollectionConverters.*

private[sourcechecks] final case class Operation(method: String, path: List[String]) {
  def name: String = s"$method ${path.mkString("/", "/", "")}"
}

private[sourcechecks] final case class GeneratedContract(operations: List[Operation], errorCodes: Set[String])

private[sourcechecks] object GeneratedContract {
  private val Variable  = """\{[^}]+}""".r
  private val ErrorCode = """result:([A-Za-z0-9._~-]+)""".r

  private val withoutSizeLimit: ObjectMapper = {
    val options = new LoaderOptions
    options.setCodePointLimit(Int.MaxValue)
    Yaml.mapper().copyWith(YAMLFactory.builder().loaderOptions(options).build())
  }

  def parse(openApi: String): GeneratedContract = {
    val paths      = Option(withoutSizeLimit.readValue(openApi, classOf[OpenAPI]).getPaths).toList.flatMap(_.asScala.toList)
    val operations = paths.flatMap { case (path, item) =>
      item.readOperationsMap().asScala.keys.toList.map(method => Operation(method.name, segments(path)))
    }
    GeneratedContract(operations, ErrorCode.findAllMatchIn(openApi).map(_.group(1)).toSet)
  }

  private def segments(path: String): List[String] =
    path.split('/').toList.filter(_.nonEmpty).map(segment => Variable.replaceAllIn(segment, RouterSources.Parameter))
}
