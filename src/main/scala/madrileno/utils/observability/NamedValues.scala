package madrileno.utils.observability

import java.util.regex.{Matcher, Pattern}
import scala.annotation.tailrec

private[observability] final class NamedValues(hides: String => Boolean) {
  import NamedValues.*

  def masked(text: String): String = maskPairs(maskElements(text), nameAndSeparator, clause)

  def maskedInMessage(text: String): String = maskPairs(text, unmistakableName, word)

  private def hidesValueOf(name: String): Boolean = !errorOrSourceFile.matcher(name).find() && hides(name)

  private def maskElements(text: String): String =
    maskAfter(openingTag, text) { tag =>
      val name = tag.group("name")
      Option.when(hidesValueOf(name.substring(name.indexOf(':') + 1)) && !tag.group().endsWith("/>")) {
        Some(text.indexOf(s"</$name", tag.end)).filter(_ >= 0).getOrElse(text.length)
      }
    }

  private def maskPairs(
    text: String,
    name: Pattern,
    unquoted: Pattern
  ): String =
    maskAfter(name, text) { pair =>
      Option.when(hidesValueOf(pair.group("name"))) {
        val quote = Option(pair.group("quote"))
        if (quote.isEmpty && emptyValue.matcher(text).region(pair.end, text.length).lookingAt()) pair.end
        else {
          val value = quote.fold(unquoted)(quotedValue).matcher(text).region(pair.end, text.length)
          val end   = if (value.lookingAt()) value.end else pair.end
          if (quote.isEmpty && end < text.length && "{[(".contains(text.charAt(end))) endOfGroup(text, end) else end
        }
      }
    }

  private def endOfGroup(text: String, start: Int): Int = {
    val tokens = quotedOrBracket.matcher(text)

    @tailrec
    def loop(from: Int, depth: Int): Int =
      if (!tokens.find(from)) text.length
      else
        text.charAt(tokens.start) match {
          case '{' | '[' | '('               => loop(tokens.end, depth + 1)
          case '}' | ']' | ')' if depth == 1 => tokens.end
          case '}' | ']' | ')'               => loop(tokens.end, depth - 1)
          case _                             => loop(tokens.end, depth)
        }

    loop(start, depth = 0)
  }

  private def maskAfter(opening: Pattern, text: String)(endOfHidden: Matcher => Option[Int]): String = {
    val openings = opening.matcher(text)

    @tailrec
    def loop(from: Int, shown: StringBuilder): String =
      if (!openings.find(from)) shown.append(text.substring(from)).toString
      else {
        val start = openings.end
        shown.append(text.substring(from, start))
        endOfHidden(openings).filter(_ > start) match {
          case Some(end) => loop(end, shown.append(Masking.Mask))
          case None      => loop(start, shown)
        }
      }

    loop(0, new StringBuilder)
  }
}

private[observability] object NamedValues {
  private val openingTag: Pattern = """<(?<name>[A-Za-z_][\w.:-]*+)(?:\s[^<>]*+)?>""".r.pattern

  private val name  = """(?:(?<![\w.-])|(?<=(?<![\w.-])--))(?<name>[A-Za-z_][\w.-]*+)"""
  private val quote = """\\{0,7}["']"""
  private val value = s"""(?:string\\(\\d{1,9}\\) )?(?<quote>$quote)?"""

  private val nameAndSeparator: Pattern =
    s"""$name(?:$quote)?\\]?\\s{0,40}(?:=>|[:=])\\s{0,40}$value""".r.pattern

  private val unmistakableName: Pattern =
    s"""$name(?:$quote\\]?\\s{0,8}(?:=>|[:=])\\s{0,8}|=)$value""".r.pattern

  private val errorOrSourceFile: Pattern = """(?:Error|Exception|\.(?:java|scala|kt|js|ts|py|rb|go|php|cs))$""".r.pattern

  private val quotedOrBracket: Pattern =
    """(?s)"(?:[^"\\]++|\\.)*+"|'(?:[^'\\]++|\\.)*+'|\\"(?:[^"\\]++|\\(?!").)*+\\"|\\'(?:[^'\\]++|\\(?!').)*+\\'|[{}\[\]()]""".r.pattern

  private val clause: Pattern = """[^,;&<>"'\r\n(){}\[\]]*+""".r.pattern
  private val word: Pattern   = """(?:(?i:Bearer|Basic|Digest|Token)\s)?[^\s\\,;&<>"'(){}\[\]]*+""".r.pattern

  private val emptyValue: Pattern = """(?:null|None)(?![^\s\\,;&<>"')}\]])|\[\s{0,8}\]|\{\s{0,8}\}""".r.pattern

  private val quotedValue: Map[String, Pattern] = {
    for {
      mark    <- List("\"", "'")
      escapes <- 0 to 7
    } yield {
      val escapedMark = if (escapes == 0) "\\\\." else s"\\\\++(?!$mark)|\\\\{${escapes + 1},}+$mark"
      ("\\" * escapes + mark) -> s"(?s)(?:[^$mark\\\\]++|$escapedMark)*+".r.pattern
    }
  }.toMap
}
