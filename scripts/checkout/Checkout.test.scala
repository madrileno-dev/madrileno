package checkout

class CheckoutSuite extends munit.FunSuite {
  private def dir(): os.Path = os.Path(os.temp.dir().toNIO.toRealPath())

  private def git(in: os.Path)(args: String*): Unit =
    os.proc("git", "-c", "user.name=t", "-c", "user.email=t@t", args).call(cwd = in, stderr = os.Pipe): Unit

  private def repo(files: String*): os.Path = {
    val root = dir() / "shop"
    os.makeDir(root)
    git(root)("init", "-q", "-b", "main")
    ("build.sbt" +: files).foreach(f => os.write(root / os.RelPath(f), "", createFolders = true))
    git(root)("add", ".")
    git(root)("commit", "-qm", "start")
    root
  }

  private def worktree(
    repo: os.Path,
    name: String,
    args: String*
  ): os.Path = {
    val path = repo / os.up / name
    git(repo)(Seq("worktree", "add", "-q") ++ args.dropRight(1) ++ Seq(path.toString) ++ args.lastOption*)
    path
  }

  test("the main checkout is not linked and lists its worktrees") {
    val main = repo()
    val inv  = worktree(main, "inv", "-b", "feat/inv", "main")
    assertEquals(Checkout.at(main), Checkout(main, linked = false, branch = Some("main"), main = None, others = List(inv)))
  }

  test("a linked worktree knows its branch and the main checkout") {
    val main = repo()
    val inv  = worktree(main, "inv", "-b", "feat/inv", "main")
    assertEquals(Checkout.at(inv), Checkout(inv, linked = true, branch = Some("feat/inv"), main = Some(main), others = List(main)))
  }

  test("a worktree sees the others, the main checkout first") {
    val main  = repo()
    val inv   = worktree(main, "inv", "-b", "inv", "main")
    val other = worktree(main, "a-first-by-name", "-b", "other", "main")
    assertEquals(Checkout.at(inv).others, List(main, other))
  }

  test("in a monorepo the paths point at the same subdirectory") {
    val main = repo("api/build.sbt")
    val inv  = worktree(main, "inv", "-b", "inv", "main")
    assertEquals(Checkout.at(inv / "api"), Checkout(inv / "api", linked = true, Some("inv"), Some(main / "api"), List(main / "api")))
    assertEquals(Checkout.at(main / "api").others, List(inv / "api"))
  }

  test("a detached worktree has no branch") {
    val main     = repo()
    val detached = Checkout.at(worktree(main, "det", "--detach", "main"))
    assertEquals((detached.linked, detached.branch), (true, None))
  }

  test("a worktree whose directory is gone is left out of others") {
    val main = repo()
    os.remove.all(worktree(main, "inv", "-b", "inv", "main"))
    assertEquals(Checkout.at(main).others, Nil)
  }

  test("a worktree of a bare repository is linked and has no main checkout") {
    val main = repo()
    val bare = main / os.up / "shop.git"
    git(main)("clone", "-q", "--bare", ".", bare.toString)
    val inv = worktree(bare, "inv", "-b", "inv", "main")
    assertEquals(Checkout.at(inv), Checkout(inv, linked = true, Some("inv"), main = None, others = Nil))
  }

  test("a directory without git stands alone") {
    val plain = dir()
    assertEquals(Checkout.at(plain), Checkout(plain, linked = false, None, None, Nil))
  }

  test("a worktree git lists under a linked path is not mistaken for another one") {
    val main  = repo()
    val inv   = worktree(main, "inv", "-b", "inv", "main")
    val alias = dir() / "alias"
    os.symlink(alias, inv / os.up)
    os.write.over(main / ".git" / "worktrees" / "inv" / "gitdir", s"${alias / "inv" / ".git"}\n")
    assertEquals(Checkout.at(inv).others, List(main))
    assertEquals(Checkout.at(main).others, List(inv))
  }

  test("what scala-cli leaves at the old path of a moved checkout is not a checkout") {
    val main = repo()
    assert(Checkout.existsAt(main))
    val left = dir() / "old"
    os.makeDir.all(left / "scripts" / ".scala-build")
    assert(!Checkout.existsAt(left))
    assert(!Checkout.existsAt(dir() / "never"))
  }

  test("the advice on a shared port or database never moves the main checkout") {
    val worktree = Checkout(os.root / "inv", linked = true, None, None, Nil)
    List(worktree.portAdvice, worktree.databaseAdvice).foreach { advice =>
      assert(advice.contains("`./scripts/feature.scala setup` gives this checkout"), advice)
    }
    val mainOrClone = worktree.copy(linked = false)
    assert(mainOrClone.portAdvice.contains("the one of the two that is not your main checkout"), mainOrClone.portAdvice)
    assert(mainOrClone.databaseAdvice.contains("setup --name <name>"), mainOrClone.databaseAdvice)
    assert(mainOrClone.databaseAdvice.contains("claim --take-over"), mainOrClone.databaseAdvice)
  }

  test("the root is the real path, so a checkout reached through a link is the same one") {
    val main = repo()
    val link = main / os.up / "link"
    os.symlink(link, main)
    assertEquals(Checkout.at(link).root, main)
  }
}
