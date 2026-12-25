package madrileno.utils.observability

import io.circe.DecodingFailure.Reason.WrongTypeExpectation
import io.circe.parser.parse
import io.circe.{CursorOp, DecodingFailure, Json, ParsingFailure}
import org.http4s.{Query, Uri}
import pl.iterators.stir.server.directives.{BodyRedactor, LogRedaction, SensitiveNames, UriRedactor}
import pureconfig.ConfigReader

final class Masking(showPersonalData: Boolean) {
  import Masking.*

  val requestLog: LogRedaction = LogRedaction.default.withNames(hides)

  def hides(name: String): Boolean =
    !isShown(name) && (SensitiveNames.default(name) || (!showPersonalData && personalNames(name)))

  def text(value: String): String = if (showPersonalData) value else emailAddress.matcher(value).replaceAll(Mask)

  def json(value: Json, alsoHide: Set[String] = Set.empty): Json = {
    def masked(value: Json): Json =
      value
        .mapString(text)
        .mapArray(_.map(masked))
        .withObject { fields =>
          val (entries, _) = fields.toList.foldLeft((Vector.empty[(String, Json)], 1)) { case ((entries, maskedKeys), (key, value)) =>
            val shownValue = if (hides(key, alsoHide)) Json.fromString(Mask) else masked(value)
            val shownKey   = text(key)
            if (shownKey == key) (entries :+ (key                                           -> shownValue), maskedKeys)
            else (entries :+ ((if (maskedKeys == 1) shownKey else s"$shownKey $maskedKeys") -> shownValue), maskedKeys + 1)
          }
          Json.fromFields(entries)
        }

    masked(value)
  }

  def body(contentType: Option[String], value: String): String = {
    val mediaType = contentType.fold("")(_.takeWhile(_ != ';').trim.toLowerCase)
    if (value.isEmpty) value
    else if (mediaType == "application/x-www-form-urlencoded") query(value)
    else
      parse(value) match {
        case Right(parsed)                         => json(parsed).noSpaces
        case Left(_) if mediaType.endsWith("json") => s"<invalid JSON, ${value.length} chars>"
        case Left(_)                               => text(value)
      }
  }

  def uri(value: Uri): Uri = {
    val byName = maskNames(value)
    byName.copy(
      path = replaced(byName.path.renderString).fold(byName.path)(Uri.Path.unsafeFromString),
      query = replaced(byName.query.renderString).fold(byName.query)(Query.unsafeFromString),
      fragment = byName.fragment.map(text)
    )
  }

  def url(value: String): String =
    Uri.fromString(value).fold(_ => text(value.takeWhile(char => char != '?' && char != '#')), uri(_).renderString)

  def failure(error: Throwable, alsoHide: Set[String] = Set.empty): String = error match {
    case failure: DecodingFailure =>
      val keys    = failure.history.collect { case CursorOp.DownField(key) => key; case CursorOp.Field(key) => key }
      val history = failure.history.map {
        case CursorOp.DownField(key) => CursorOp.DownField(text(key))
        case CursorOp.Field(key)     => CursorOp.Field(text(key))
        case other                   => other
      }
      val path    = if (history.isEmpty) "the top level" else CursorOp.opsToPath(history)
      val message = failure.reason match {
        case _ if keys.exists(hides(_, alsoHide))  => "the value is masked"
        case WrongTypeExpectation(expected, value) => DecodingFailure(WrongTypeExpectation(expected, json(value, alsoHide)), Nil).message
        case _                                     => text(failure.message)
      }
      s"at $path: $message"
    case _: ParsingFailure => "invalid JSON"
    case other             => text(other.toString)
  }

  private def hides(name: String, alsoHide: Set[String]): Boolean = hides(name) || (!showPersonalData && alsoHide(name))

  private val maskNames: Uri => Uri = UriRedactor.query(hides).andThen(UriRedactor.userInfo).andThen(UriRedactor.fragment(hides))

  private def query(value: String): String = uri(Uri(query = Query.unsafeFromString(value))).query.renderString

  private def replaced(value: String): Option[String] = Some(text(value)).filter(_ != value)
}

object Masking {
  final case class Config(showPersonalData: Boolean) derives ConfigReader

  val default: Masking = new Masking(showPersonalData = false)

  val personal: Set[String] = Set(
    "email",
    "phone",
    "mobile",
    "full name",
    "first name",
    "last name",
    "middle name",
    "given name",
    "family name",
    "surname",
    "avatar",
    "picture",
    "birth date",
    "date of birth",
    "birthday",
    "street",
    "postal address",
    "home address",
    "postcode",
    "postal code",
    "zip code",
    "iban",
    "passport",
    "national id"
  )

  val shown: Set[String] = Set("emailVerified", "flagKey", "storageKey", "targetingKey")

  def isPersonal(name: String): Boolean = !isShown(name) && personalNames(name)

  private[observability] val Mask = BodyRedactor.Mask

  private val shownNames: Set[String]          = shown.map(normalized)
  private val personalNames: String => Boolean = SensitiveNames.matching(personal, suffixes = Set.empty)

  private val emailAddress = {
    val character = """[^\s@"'<>(),;:=/]"""
    s"""(?<!$character)$character+(?:@|%40)[^\\s@"'<>(),;:=&/\\\\]*""".r.pattern
  }

  private def isShown(name: String): Boolean = shownNames(normalized(name))

  private def normalized(name: String): String = name.filter(_.isLetterOrDigit).toLowerCase
}
