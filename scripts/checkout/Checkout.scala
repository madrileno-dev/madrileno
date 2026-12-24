package checkout

import scala.util.Try

final case class Checkout(
  root: os.Path,
  linked: Boolean,
  branch: Option[String],
  main: Option[os.Path],
  others: List[os.Path]) {

  private val setup = "`./scripts/feature.scala setup` gives this checkout a port and a database of its own"

  def portAdvice: String =
    if (linked) setup
    else "run `./scripts/feature.scala setup` in the one of the two that is not your main checkout (with `--name <name>` if it is a clone)"

  def databaseAdvice: String =
    if (linked) setup
    else
      "a second clone gets one of its own with `./scripts/feature.scala setup --name <name>`; " +
        "if this checkout is the one to keep it, `./scripts/app.scala claim --take-over`"
}

object Checkout {
  def at(root: os.Path): Checkout = {
    val here = real(root)
    git(here, "rev-parse", "--path-format=absolute", "--git-dir", "--git-common-dir") match {
      case Some(List(gitDir, commonDir)) =>
        val linked = gitDir != commonDir
        val inRepo = os.RelPath(git(here, "rev-parse", "--show-prefix").flatMap(_.headOption).getOrElse("").stripSuffix("/"))
        val trees  = worktrees(here).map(_.map(_ / inRepo).filter(os.isDir).map(real))
        Checkout(
          root = here,
          linked = linked,
          branch = git(here, "symbolic-ref", "--short", "-q", "HEAD").flatMap(_.headOption),
          main = trees.headOption.flatten.filter(_ => linked),
          others = trees.flatten.filter(_ != here)
        )
      case _ => Checkout(here, linked = false, branch = None, main = None, others = Nil)
    }
  }

  def existsAt(dir: os.Path): Boolean = os.isFile(dir / "build.sbt")

  def missingEnv(linked: Boolean): String =
    if (linked) "no .env in this worktree: run `./scripts/feature.scala setup`, which gives it a port and a database of its own"
    else "no .env: `cp .env.sample .env` first"

  private def real(path: os.Path): os.Path = os.Path(path.toNIO.toRealPath())

  private def worktrees(here: os.Path): List[Option[os.Path]] =
    git(here, "worktree", "list", "--porcelain")
      .getOrElse(Nil)
      .foldLeft(List.empty[Option[os.Path]]) {
        case (found, s"worktree $path") => Some(os.Path(path)) :: found
        case (_ :: earlier, "bare")     => None :: earlier
        case (found, _)                 => found
      }
      .reverse

  private def git(in: os.Path, args: String*): Option[List[String]] =
    Try(os.proc("git", args).call(cwd = in, check = false, stderr = os.Pipe, destroyOnExit = false)).toOption
      .filter(_.exitCode == 0)
      .map(_.out.lines().toList)
}
