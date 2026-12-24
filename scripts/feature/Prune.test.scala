package feature

import checkout.{DatabaseServer, DatabaseState, Ownership}

import scala.collection.mutable.ListBuffer

class PruneSuite extends munit.FunSuite {
  private val here = os.root / "work" / "shop"
  private val old  = os.root / "work" / "old"

  private class Server(comments: (String, String)*)(failing: Map[String, String] = Map.empty) extends DatabaseServer {
    val dropped                                                       = ListBuffer.empty[String]
    def state(database: String): Either[String, DatabaseState]        = Right(DatabaseState.Missing)
    def create(database: String): Either[String, Unit]                = Right(())
    def comment(database: String, text: String): Either[String, Unit] = Right(())
    def commented(): Either[String, List[(String, String)]]           = Right(comments.toList)
    def drop(database: String): Either[String, Unit]                  = failing.get(database).toLeft(dropped += database: Unit)
  }

  private def server(failing: (String, String)*) =
    Server(
      "postgres"  -> "default administrative connection database",
      "shop"      -> Ownership.text(here),
      "shop_old"  -> Ownership.text(old),
      "shop_old2" -> Ownership.text(old / "2")
    )(failing.toMap)

  private def run(server: Server, names: String*)(inUse: String*) = Prune.run(server, names, inUse.toSet, Set(here))

  test("prune lists only databases whose checkout is gone, and drops nothing") {
    val databases   = server()
    val Right(rows) = run(databases)(): @unchecked
    assert(rows.exists(row => row.contains("shop_old ") && row.contains(old.toString)), rows)
    assert(rows.exists(_.contains("shop_old2")), rows)
    assert(!rows.exists(row => row.contains("postgres") || row.startsWith("shop ")), rows)
    assertEquals(databases.dropped.toList, Nil)
  }

  test("a database that a checkout of this project still uses is not listed: the checkout was moved") {
    val Right(rows) = run(server())("shop_old"): @unchecked
    assert(!rows.exists(_.contains("shop_old ")), rows)
    assert(run(server(), "shop_old")("shop_old").isLeft)
  }

  test("with nothing to prune it says so") {
    assertEquals(run(Server("shop" -> Ownership.text(here))())(), Right(List("no database of a missing checkout")))
  }

  test("prune drops exactly the named ones") {
    val databases = server()
    assertEquals(run(databases, "shop_old")(), Right(List("dropped shop_old")))
    assertEquals(databases.dropped.toList, List("shop_old"))
  }

  test("one name that is not on the list: nothing is dropped") {
    val databases = server()
    val refusal   = run(databases, "shop_old", "shop")()
    assert(refusal.left.exists(reason => reason.contains("shop") && reason.contains("nothing was dropped")), refusal)
    assertEquals(databases.dropped.toList, Nil)
  }

  test("a database in use is reported and the others are still dropped") {
    val databases = server("shop_old" -> "database shop_old is still in use")
    val outcome   = run(databases, "shop_old", "shop_old2")()
    assert(outcome.left.exists(text => text.contains("still in use") && text.contains("dropped shop_old2")), outcome)
    assertEquals(databases.dropped.toList, List("shop_old2"))
  }
}
