package feature

import checkout.Checkout

import java.util.regex.{Matcher, Pattern}

object EnvFile {
  def set(text: String, values: Seq[(String, String)]): String =
    values.foldLeft(text) { case (current, (key, value)) =>
      val assignment =
        raw"""(?m)^([ \t]*(?:export[ \t]+)?${Pattern.quote(key)}[ \t]*=[ \t]*)(?:'[^'\r\n]*'|"[^"\r\n]*"|[^\r\n]*?(?=[ \t]+#|[ \t]*$$))""".r
      if (assignment.findFirstIn(current).isDefined) assignment.replaceAllIn(current, found => Matcher.quoteReplacement(found.group(1) + value))
      else append(current, s"$key=$value")
    }

  def source(here: Checkout): Option[os.Path] =
    (Some(here.root / ".env") ++ here.main.map(_ / ".env") ++ Some(here.root / ".env.sample")).find(os.isFile(_))

  def write(
    target: os.Path,
    text: String,
    from: os.Path
  ): Unit = {
    val source = os.Path(from.toNIO.toRealPath())
    if (os.isLink(target)) os.remove(target)
    if (!os.exists(target)) os.copy(source, target)
    os.write.over(target, text)
  }

  private def append(text: String, line: String): String = {
    val lineBreak = if (text.contains("\r\n")) "\r\n" else "\n"
    val complete  = if (text.isEmpty || text.endsWith("\n")) text else text + lineBreak
    complete + line + lineBreak
  }
}
