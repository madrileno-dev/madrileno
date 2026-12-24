package checkout

import scala.util.Try

enum Owner {
  case Nobody
  case Mine
  case Other(checkout: os.Path)
  case Gone(checkout: os.Path)
  case Foreign(comment: String)
}

object Ownership {
  val Prefix: String = "dev checkout: "

  def text(checkout: os.Path): String = s"$Prefix$checkout"

  def checkoutIn(comment: String): Option[os.Path] =
    Option.when(comment.startsWith(Prefix))(comment.stripPrefix(Prefix)).flatMap(path => Try(os.Path(path)).toOption)

  def of(
    comment: Option[String],
    me: os.Path,
    exists: os.Path => Boolean
  ): Owner =
    comment.fold(Owner.Nobody) { text =>
      checkoutIn(text) match {
        case None                     => Owner.Foreign(text)
        case Some(dir) if dir == me   => Owner.Mine
        case Some(dir) if exists(dir) => Owner.Other(dir)
        case Some(dir)                => Owner.Gone(dir)
      }
    }
}
