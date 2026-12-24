package madrileno.utils.observability

import io.circe.Json

import java.time.Instant
import scala.util.Try

object SanitizedJson {
  private val uuid      = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}".r
  private val fieldName = "[A-Za-z_][A-Za-z0-9_]*".r

  def apply(json: Json): Json =
    json.fold(
      Json.Null,
      Json.fromBoolean,
      _ => Json.fromString("<number>"),
      text => Json.fromString(if (uuid.matches(text) || isTimestamp(text)) text else s"<string ${text.length}>"),
      items => Json.fromValues(items.map(apply)),
      fields =>
        Json.fromFields(fields.toList.zipWithIndex.map { case ((key, value), index) =>
          (if (fieldName.matches(key) || uuid.matches(key)) key else s"<key ${index + 1}>") -> apply(value)
        })
    )

  private def isTimestamp(text: String): Boolean = Try(Instant.parse(text)).isSuccess
}
