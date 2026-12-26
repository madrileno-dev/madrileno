package madrileno.utils.observability

import cats.effect.IO
import io.circe.DecodingFailure.Reason.{MissingField, WrongTypeExpectation}
import io.circe.parser.parse
import io.circe.{CursorOp, DecodingFailure, Json, ParsingFailure}
import org.http4s.{MediaType, Query, Response, Uri}
import pl.iterators.stir.server.directives.{BodyRedactor, LogRedaction, LoggedBody, SensitiveNames, UriRedactor}
import pureconfig.ConfigReader
import skunk.RedactionStrategy

final class Masking(showPersonalData: Boolean, showContents: Boolean = true) {
  import Masking.*

  val requestLog: LogRedaction = {
    val masked = LogRedaction.default.withNames(hides)
    if (showContents) masked.withBodyRedactor(BodyRedactor.eval(body => IO(completeJson(body)), prefixSafe = true))
    else masked.withBodyRedactor(BodyRedactor.eval(body => IO(BodyRedactor.Hidden(refusalType(body))))).hideRejectionValues
  }

  val sqlValues: RedactionStrategy = if (showContents) RedactionStrategy.OptIn else RedactionStrategy.All

  def withoutPersonalData: Masking = new Masking(showPersonalData = false, showContents)

  def hides(name: String): Boolean =
    !isShown(name) && (secretNames(name) || (!showPersonalData && personalNames(name)))

  def text(value: String): String = {
    val named = namedValues.maskedInMessage(value)
    if (showPersonalData) named else emailAddress.matcher(named).replaceAll(Mask)
  }

  private[observability] def json(value: Json, alsoHide: Set[String] = Set.empty): Json = {
    def masked(depth: Int)(value: Json): Json =
      if (depth > MaxDepth && (value.isArray || value.isObject)) Json.fromString(s"<nested deeper than $MaxDepth>")
      else
        value
          .mapString(text)
          .mapArray(_.map(masked(depth + 1)))
          .withObject { fields =>
            val (entries, _) = fields.toList.foldLeft((Vector.empty[(String, Json)], 1)) { case ((entries, maskedKeys), (key, value)) =>
              val shownValue = if (hides(key, alsoHide) && !isEmpty(value)) Json.fromString(Mask) else masked(depth + 1)(value)
              val shownKey   = text(key)
              if (shownKey == key) (entries :+ (key                                           -> shownValue), maskedKeys)
              else (entries :+ ((if (maskedKeys == 1) shownKey else s"$shownKey $maskedKeys") -> shownValue), maskedKeys + 1)
            }
            Json.fromFields(entries)
          }

    masked(depth = 1)(value)
  }

  def payload(value: Json, alsoHide: Set[String] = Set.empty): String =
    if (showContents) json(value, alsoHide).noSpaces else "<hidden>"

  def body(contentType: Option[String], value: String): String = {
    val mediaType = contentType.fold("")(_.takeWhile(_ != ';').trim.toLowerCase)
    if (value.isEmpty) value
    else if (!showContents) s"<hidden, ${value.length} chars>"
    else if (isBinary(mediaType, value)) s"<${if (mediaType.isEmpty) "binary" else mediaType}>"
    else if (mediaType == "application/x-www-form-urlencoded") query(value)
    else
      parse(value) match {
        case Right(parsed) => json(parsed).noSpaces
        case Left(_)       =>
          val lines  = value.linesIterator.map(line => jsonLine(line).toRight(line)).toList
          val isJson = brokenJson.matcher(value).lookingAt()
          if (isJson && lines.exists(_.left.exists(!_.isBlank))) s"<invalid JSON, ${value.length} chars>"
          else named(if (lines.exists(_.isRight)) lines.map(_.merge).mkString("\n") else value)
      }
  }

  def named(value: String): String = text(namedValues.masked(value))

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
      val history = failure.history.map {
        case CursorOp.DownField(key) => CursorOp.DownField(text(key))
        case CursorOp.Field(key)     => CursorOp.Field(text(key))
        case other                   => other
      }
      val path = if (history.isEmpty) "the top level" else CursorOp.opsToPath(history)
      s"at $path: ${reason(failure, alsoHide, isHidden = !showContents || isNamed(failure, alsoHide))}"
    case _: ParsingFailure => "invalid JSON"
    case other             => text(other.toString)
  }

  def reason(failure: DecodingFailure): String = reason(failure, Set.empty, isHidden = isNamed(failure, Set.empty))

  private def isNamed(failure: DecodingFailure, alsoHide: Set[String]): Boolean =
    failure.history.collect { case CursorOp.DownField(key) => key; case CursorOp.Field(key) => key }.exists(hides(_, alsoHide))

  private def reason(
    failure: DecodingFailure,
    alsoHide: Set[String],
    isHidden: Boolean
  ): String =
    failure.reason match {
      case MissingField                                                         => failure.message
      case WrongTypeExpectation(expected, value) if isHidden && !isEmpty(value) => s"wrong type, expecting $expected"
      case WrongTypeExpectation(expected, value) => DecodingFailure(WrongTypeExpectation(expected, json(value, alsoHide)), Nil).message
      case _ if isHidden                         => "the value is masked"
      case _                                     => text(failure.message)
    }

  private def hides(name: String, alsoHide: Set[String]): Boolean = hides(name) || alsoHide(name)

  private val namedValues = new NamedValues(hides)

  private def refusalType(body: LoggedBody): Option[String] = body.message match {
    case response: Response[?] if response.status.code >= 400 => parse(body.text).toOption.flatMap(_.hcursor.get[String]("type").toOption)
    case _                                                    => None
  }

  private def completeJson(body: LoggedBody): BodyRedactor.Outcome =
    Option
      .when(body.isJson && !body.truncated)(body.text)
      .flatMap(parse(_).toOption)
      .fold(BodyRedactor.Skip)(parsed => BodyRedactor.Text(json(parsed).noSpaces))

  private def jsonLine(line: String): Option[String] = {
    val prefix = if (line.startsWith("data:")) "data: " else ""
    Some(line.stripPrefix("data:").trim)
      .filter(rest => rest.startsWith("{") || rest.startsWith("["))
      .flatMap(parse(_).toOption)
      .map(parsed => s"$prefix${json(parsed).noSpaces}")
  }

  private def isBinary(mediaType: String, value: String): Boolean = {
    val isText      = mediaType.startsWith("text/") || textSubtypes.exists(mediaType.endsWith)
    def looksBinary = value.exists(char => char == '\uFFFD' || (char.isControl && !char.isWhitespace))
    !isText && (MediaType.parse(mediaType).exists(_.binary) || looksBinary)
  }

  private val maskNames: Uri => Uri = UriRedactor.query(hides).andThen(UriRedactor.userInfo).andThen(UriRedactor.fragment(hides))

  private def query(value: String): String = uri(Uri(query = Query.unsafeFromString(value))).query.renderString

  private def replaced(value: String): Option[String] = Some(text(value)).filter(_ != value)
}

object Masking {
  final case class Config(showPersonalData: Boolean, showContents: Boolean) derives ConfigReader

  val default: Masking = new Masking(showPersonalData = false)

  def apply(config: Config): Masking = new Masking(config.showPersonalData, config.showContents)

  val secret: Set[String] =
    SensitiveNames.words ++ Set("pin", "pin code", "recovery code", "backup code", "passcode", "totp", "card number", "connection string")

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
    "dob",
    "birthday",
    "street",
    "postal address",
    "home address",
    "shipping address",
    "billing address",
    "delivery address",
    "postcode",
    "postal code",
    "zip code",
    "iban",
    "passport",
    "national id"
  )

  val shown: Set[String] = Set(
    "access control allow credentials",
    "auth provider",
    "authorization endpoint",
    "billing address id",
    "cache creation input tokens",
    "cache read input tokens",
    "cached tokens",
    "completion tokens",
    "completion tokens details",
    "delivery address id",
    "email notifications",
    "email verified",
    "flag key",
    "idempotency key",
    "input tokens",
    "is mobile",
    "keys",
    "max completion tokens",
    "max output tokens",
    "max tokens",
    "output tokens",
    "phone verified",
    "prompt tokens",
    "prompt tokens details",
    "public key",
    "reasoning tokens",
    "sec ch ua mobile",
    "session count",
    "shipping address id",
    "sort key",
    "storage key",
    "targeting key",
    "token count",
    "token endpoint",
    "token type",
    "total tokens",
    "x idempotency key"
  )

  private[observability] val Mask = BodyRedactor.Mask

  private val MaxDepth = 256

  private val textSubtypes = List("json", "xml", "x-www-form-urlencoded")

  private val brokenJson = """\s*(?:\{|\[\s*[\[{"])""".r.pattern

  private val shownNames: Set[String]          = shown.map(normalized)
  private val secretNames: String => Boolean   = SensitiveNames.matching(secret)
  private val personalNames: String => Boolean =
    SensitiveNames.matching(personal ++ personal.filter(_.endsWith("s")).map(_ + "es"), suffixes = Set.empty)

  private val emailAddress = {
    val character  = """[^\s@"'<>(),;:=/]"""
    val objectHash = """(?=[a-f]*\d)[0-9a-f]{6,8}(?![\w-]|\.[\p{L}\p{N}])"""
    s"""(?<!$character)(?:$character+(?:@(?!$objectHash)|%40)|(?<=:)$character+@)[^\\s@"'<>(),;:=&/\\\\]*""".r.pattern
  }

  private def isEmpty(value: Json): Boolean =
    value.isNull || value.asString.exists(_.isEmpty) || value.asArray.exists(_.isEmpty) || value.asObject.exists(_.isEmpty)

  private def isShown(name: String): Boolean = shownNames(normalized(name))

  private def normalized(name: String): String = name.filter(_.isLetterOrDigit).toLowerCase
}
