package init

import java.util.regex.Matcher
import scala.util.matching.Regex

object Rename {
  private val upstream  = """(?<!@)\bmadrileno-dev/\S+|\bmadrileno\.dev\b|\.madrileno-(?:ref|mcp)\b|\bmadrileno:workspace\b"""
  private val inPackage = """madrileno(?=\.)|(?<=\bscala/)madrileno\b"""
  private val Mention   = s"($upstream)|($inPackage)|\\bmadrileno\\b".r

  def apply(name: String, packageName: String)(text: String): String =
    Mention.replaceAllIn(text, mention => Matcher.quoteReplacement(replacement(mention, name, packageName)))

  private def replacement(
    mention: Regex.Match,
    name: String,
    packageName: String
  ): String =
    if (mention.group(1) != null) mention.matched
    else if (mention.group(2) != null) packageName
    else name
}
