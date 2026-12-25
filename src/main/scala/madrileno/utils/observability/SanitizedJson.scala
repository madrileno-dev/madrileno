package madrileno.utils.observability

import io.circe.{CursorOp, DecodingFailure, Json}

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
          (if (isSafeKey(key)) key else s"<key ${index + 1}>") -> apply(value)
        })
    )

  def path(failure: DecodingFailure): String = {
    val sanitized = failure.history.map {
      case CursorOp.DownField(key) if !isSafeKey(key) => CursorOp.DownField("<key>")
      case CursorOp.Field(key) if !isSafeKey(key)     => CursorOp.Field("<key>")
      case op                                         => op
    }
    if (sanitized.isEmpty) "the top level" else CursorOp.opsToPath(sanitized)
  }

  private def isSafeKey(key: String): Boolean = fieldName.matches(key) || uuid.matches(key)

  private def isTimestamp(text: String): Boolean = Try(Instant.parse(text)).isSuccess
}
