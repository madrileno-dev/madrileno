package feature

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Locale

object Names {
  private val MaxBytes = 63

  def slug(name: String): String =
    name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").stripPrefix("_").stripSuffix("_")

  def hash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)).take(3).map(byte => f"$byte%02x").mkString

  def database(base: String, slug: String): String = {
    val full = s"${base}_$slug"
    if (full.getBytes(UTF_8).length <= MaxBytes) full
    else {
      val suffix = s"_${hash(full)}"
      full.inits.find(_.getBytes(UTF_8).length <= MaxBytes - suffix.length).getOrElse("") + suffix
    }
  }
}
