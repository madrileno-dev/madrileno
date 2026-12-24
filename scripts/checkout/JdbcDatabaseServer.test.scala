package checkout

import java.net.ServerSocket
import java.sql.{Connection, DriverManager}
import scala.util.Using

class JdbcDatabaseServerSuite extends munit.FunSuite {
  private val name = "Wine-Cellar_it's"
  private val port = sys.env.get("CHECKOUT_TEST_PG_PORT").flatMap(_.toIntOption)

  private def settings(user: String = "postgres", password: String = "postgres"): Settings = {
    assume(port.isDefined, "CHECKOUT_TEST_PG_PORT is not set")
    Settings(9000, "localhost", port.get, Some(name), user, password)
  }

  private def connect(database: String): Connection =
    DriverManager.getConnection(s"jdbc:postgresql://localhost:${port.get}/$database", "postgres", "postgres")

  private def sql(statements: String*): Unit =
    Using.resource(connect("postgres"))(connection => statements.foreach(s => Using.resource(connection.createStatement())(_.execute(s))))

  test("creates, comments, lists and drops a database whose name and owner need quoting") {
    val server = new JdbcDatabaseServer(settings())
    val text   = Ownership.text(os.root / "tmp" / "it's here")
    assertEquals(server.state(name), Right(DatabaseState.Missing))
    assertEquals(server.create(name), Right(()))
    assertEquals(server.state(name), Right(DatabaseState.Present(None)))
    assertEquals(server.comment(name, text), Right(()))
    assertEquals(server.state(name), Right(DatabaseState.Present(Some(text))))
    assertEquals(server.commented().map(_.filter(_._1 == name)), Right(List(name -> text)))
    assertEquals(server.drop(name), Right(()))
    assertEquals(server.state(name), Right(DatabaseState.Missing))
  }

  test("a database with an open connection is not dropped") {
    val server = new JdbcDatabaseServer(settings())
    assertEquals(server.create(name), Right(()))
    Using.resource(connect("Wine-Cellar_it%27s")) { _ =>
      val refusal = server.drop(name)
      assert(refusal.left.exists(_.contains("still in use")), refusal)
    }
    Thread.sleep(200)
    assertEquals(server.drop(name), Right(()))
  }

  test("a wrong or missing password points at the .env") {
    List("wrong", "").foreach { password =>
      val refusal = new JdbcDatabaseServer(settings(password = password)).state(name)
      assert(refusal.left.exists(_.contains("PG_PASSWORD")), refusal)
    }
  }

  test("a server that is not there points at docker compose, in one line") {
    val free    = { val s = new ServerSocket(0); val p = s.getLocalPort; s.close(); p }
    val refusal = new JdbcDatabaseServer(Settings(9000, "localhost", free, Some(name), "postgres", "")).state(name)
    assert(refusal.left.exists(reason => reason.contains("docker compose up -d") && !reason.contains("\n")), refusal)
  }

  test("a role that may not connect to the postgres database still learns that its own is missing, and may not create it") {
    val asApp = settings(user = "checkout_test", password = "w").copy(pgDatabase = Some("checkout_test"))
    sql("CREATE ROLE checkout_test LOGIN PASSWORD 'w'", "REVOKE CONNECT ON DATABASE postgres FROM PUBLIC")
    try {
      val server = new JdbcDatabaseServer(asApp)
      assertEquals(server.state("checkout_test"), Right(DatabaseState.Missing))
      assert(server.create("checkout_test").left.exists(_.contains("permission denied")), server.create("checkout_test"))
    } finally sql("GRANT CONNECT ON DATABASE postgres TO PUBLIC", "DROP ROLE checkout_test")
  }

  test("a role that may not connect to the postgres database is served from its own") {
    val asApp = settings(user = "checkout_test", password = "w").copy(pgDatabase = Some("checkout_test"))
    sql(
      "CREATE ROLE checkout_test LOGIN PASSWORD 'w'",
      "CREATE DATABASE checkout_test OWNER checkout_test",
      "REVOKE CONNECT ON DATABASE postgres FROM PUBLIC"
    )
    try assertEquals(new JdbcDatabaseServer(asApp).state("checkout_test"), Right(DatabaseState.Present(None)))
    finally sql("GRANT CONNECT ON DATABASE postgres TO PUBLIC", "DROP DATABASE checkout_test", "DROP ROLE checkout_test")
  }
}
