package checkout

import scala.collection.mutable.ListBuffer

class DevDatabaseSuite extends munit.FunSuite {
  private val me       = os.root / "work" / "inv"
  private val other    = os.root / "work" / "shop"
  private val gone     = os.root / "work" / "old"
  private val settings = Settings(20410, "localhost", 55432, Some("shop_inv"), "app", "secret")

  private class Memory(
    var databases: Map[String, Option[String]],
    createResult: Either[String, Unit] = Right(()),
    commentResult: Either[String, Unit] = Right(()))
      extends DatabaseServer {
    val calls                                                  = ListBuffer.empty[String]
    def state(database: String): Either[String, DatabaseState] =
      Right(databases.get(database).fold(DatabaseState.Missing)(DatabaseState.Present(_)))
    def create(database: String): Either[String, Unit] = {
      calls += s"create $database"
      createResult.map(_ => databases += database -> None)
    }
    def comment(database: String, text: String): Either[String, Unit] = {
      calls += s"comment $database"
      commentResult.map(_ => databases += database -> Some(text))
    }
    def commented(): Either[String, List[(String, String)]] = Right(databases.toList.collect { case (name, Some(text)) => name -> text })
    def drop(database: String): Either[String, Unit]        = Left("not used here")
  }

  private def existing(comment: Option[String]) = Memory(Map("shop_inv" -> comment))
  private def on(
    server: Memory,
    settings: Settings = settings,
    linked: Boolean = true
  ) =
    new DevDatabase(settings, server, Checkout(me, linked, None, None, Nil), Set(me, other))

  private val unowned = List(None, Some(Ownership.text(gone)), Some("made by the ops team"))

  test("prepare creates a missing database and marks it as this checkout's") {
    val server       = Memory(Map.empty)
    val Right(notes) = on(server).prepare(): @unchecked
    assertEquals(server.databases, Map("shop_inv" -> Some(Ownership.text(me))))
    assert(notes.mkString.contains("created database shop_inv"), notes)
  }

  test("prepare never writes a comment on a database that was already there") {
    (Some(Ownership.text(me)) :: unowned).foreach { comment =>
      val server = existing(comment)
      assertEquals(on(server).prepare(), Right(Nil))
      assertEquals(server.calls.toList, Nil)
    }
  }

  test("prepare refuses another existing checkout's database and names it") {
    val server       = existing(Some(Ownership.text(other)))
    val Left(reason) = on(server).prepare(): @unchecked
    List("shop_inv", other.toString, "./scripts/feature.scala setup").foreach(part => assert(reason.contains(part), reason))
    assertEquals(server.calls.toList, Nil)
  }

  test("outside a linked worktree the refusal offers a clone its own database, or this checkout the take-over") {
    val Left(reason) = on(existing(Some(Ownership.text(other))), linked = false).prepare(): @unchecked
    List(other.toString, "setup --name <name>", "claim --take-over").foreach(part => assert(reason.contains(part), reason))
  }

  test("a remote host is left alone") {
    val server = Memory(Map.empty)
    val remote = on(server, settings.copy(pgHost = "db.example.com"))
    assertEquals(remote.prepare(), Right(Nil))
    assertEquals(remote.owner(), Right(None))
    List(remote.resettable(), remote.claim(takeOver = true)).foreach {
      case Left(reason) => assert(reason.contains("db.example.com"), reason)
      case other        => fail(s"expected a refusal, got $other")
    }
    assertEquals(server.calls.toList, Nil)
  }

  test("without a database name there is nothing to prepare, reset or claim") {
    val nameless = on(Memory(Map.empty), settings.copy(pgDatabase = None))
    assertEquals(nameless.prepare(), Right(Nil))
    assert(nameless.resettable().left.exists(_.contains("PG_DATABASE")), nameless.resettable())
  }

  test("without the right to create, the message holds the command for an administrator") {
    val Left(reason) = on(Memory(Map.empty, createResult = Left("permission denied to create database"))).prepare(): @unchecked
    assert(reason.contains("permission denied") && reason.contains("""CREATE DATABASE "shop_inv" OWNER "app""""), reason)
  }

  test("without the right to comment, a warning, and the start goes on") {
    val Right(notes) = on(Memory(Map.empty, commentResult = Left("must be owner"))).prepare(): @unchecked
    assert(notes.exists(note => note.contains("warning") && note.contains("must be owner")), notes)
  }

  test("only an owned database can be reset") {
    assertEquals(on(existing(Some(Ownership.text(me)))).resettable(), Right(true))
    assertEquals(on(Memory(Map.empty)).resettable(), Right(false))
    unowned.foreach { comment =>
      val refusal = on(existing(comment)).resettable()
      assert(refusal.left.exists(_.contains("./scripts/app.scala claim")), refusal)
    }
    val others = on(existing(Some(Ownership.text(other)))).resettable()
    assert(others.left.exists(_.contains(other.toString)), others)
  }

  test("claim takes a database nobody owns, and says what the comment was") {
    unowned.foreach { comment =>
      val server         = existing(comment)
      val Right(message) = on(server).claim(takeOver = false): @unchecked
      assertEquals(server.databases, Map("shop_inv" -> Some(Ownership.text(me))))
      comment.foreach(text => assert(message.contains(text.stripPrefix(Ownership.Prefix)), message))
    }
  }

  test("claim needs --take-over for another existing checkout, and names it either way") {
    val server        = existing(Some(Ownership.text(other)))
    val Left(refusal) = on(server).claim(takeOver = false): @unchecked
    assert(refusal.contains(other.toString) && refusal.contains("--take-over"), refusal)
    assertEquals(server.calls.toList, Nil)
    val Right(message) = on(server).claim(takeOver = true): @unchecked
    assert(message.contains(other.toString), message)
    assertEquals(server.databases, Map("shop_inv" -> Some(Ownership.text(me))))
  }

  test("claim on a missing database says that start creates it") {
    val refusal = on(Memory(Map.empty)).claim(takeOver = false)
    assert(refusal.left.exists(_.contains("./scripts/app.scala start")), refusal)
  }

  test("a claim that cannot be written down fails") {
    val refusal = on(Memory(Map("shop_inv" -> None), commentResult = Left("must be owner"))).claim(takeOver = false)
    assert(refusal.left.exists(_.contains("must be owner")), refusal)
  }
}
