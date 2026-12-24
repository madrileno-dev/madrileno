package checkout

import java.sql.{Connection, DriverManager, ResultSet, SQLException, Statement}
import scala.util.Using

enum DatabaseState {
  case Missing
  case Present(comment: Option[String])
}

trait DatabaseServer {
  def state(database: String): Either[String, DatabaseState]
  def create(database: String): Either[String, Unit]
  def comment(database: String, text: String): Either[String, Unit]
  def commented(): Either[String, List[(String, String)]]
  def drop(database: String): Either[String, Unit]
}

object DatabaseServer {
  def identifier(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""
  def literal(text: String): String    = "'" + text.replace("'", "''") + "'"
}

final class JdbcDatabaseServer(settings: Settings) extends DatabaseServer {
  import DatabaseServer.*

  private val where = s"${settings.pgHost}:${settings.pgPort}"

  def state(database: String): Either[String, DatabaseState] =
    query(s"SELECT shobj_description(oid, 'pg_database') FROM pg_database WHERE datname = ${literal(database)}")(_.getString(1))
      .map(_.headOption.fold(DatabaseState.Missing)(comment => DatabaseState.Present(Option(comment)))) match {
      case Left(_) if missing(database) => Right(DatabaseState.Missing)
      case result                       => result
    }

  def create(database: String): Either[String, Unit] = execute(s"CREATE DATABASE ${identifier(database)}")

  def comment(database: String, text: String): Either[String, Unit] =
    execute(s"COMMENT ON DATABASE ${identifier(database)} IS ${literal(text)}")

  def commented(): Either[String, List[(String, String)]] =
    query("SELECT datname, shobj_description(oid, 'pg_database') FROM pg_database WHERE NOT datistemplate ORDER BY datname") { row =>
      (row.getString(1), Option(row.getString(2)))
    }.map(_.collect { case (name, Some(text)) => name -> text })

  def drop(database: String): Either[String, Unit] =
    withStatement(_.execute(s"DROP DATABASE ${identifier(database)}")).map(_ => ()).left.map {
      case failure if failure.getSQLState == "55006" => s"database $database is still in use: stop the app that is connected to it first"
      case failure                                   => explain(failure)
    }

  private def execute(sql: String): Either[String, Unit] = withStatement(_.execute(sql)).map(_ => ()).left.map(explain)

  private def query[A](sql: String)(read: ResultSet => A): Either[String, List[A]] =
    withStatement { statement =>
      Using.resource(statement.executeQuery(sql))(rows => Iterator.continually(rows).takeWhile(_.next()).map(read).toList)
    }.left.map(explain)

  private def withStatement[A](use: Statement => A): Either[SQLException, A] =
    connect().flatMap { connection =>
      Using.resource(connection) { open =>
        try Right(Using.resource(open.createStatement())(use))
        catch { case failure: SQLException => Left(failure) }
      }
    }

  private def connect(): Either[SQLException, Connection] = {
    val first = connect("postgres")
    first.left.toOption.filterNot(unreachable).flatMap(_ => settings.pgDatabase) match {
      case Some(own) => connect(own).left.flatMap(_ => first)
      case None      => first
    }
  }

  private def connect(database: String): Either[SQLException, Connection] = {
    val host = if (settings.pgHost.contains(":")) s"[${settings.pgHost}]" else settings.pgHost
    val url  = s"jdbc:postgresql://$host:${settings.pgPort}/${java.net.URLEncoder.encode(database, "UTF-8")}?connectTimeout=3&loginTimeout=5"
    try Right(DriverManager.getConnection(url, settings.pgUser, settings.pgPassword))
    catch { case failure: SQLException => Left(failure) }
  }

  private def missing(database: String): Boolean =
    connect(database).fold(failure => sqlState(failure) == "3D000", connection => { connection.close(); false })

  private def unreachable(failure: SQLException): Boolean = sqlState(failure).startsWith("08") && !refused(failure)

  private def refused(failure: SQLException): Boolean = Set("28P01", "28000", "08004")(sqlState(failure))

  private def sqlState(failure: SQLException): String = Option(failure.getSQLState).getOrElse("")

  private def explain(failure: SQLException): String =
    if (refused(failure)) s"Postgres at $where refused user ${settings.pgUser}: check PG_USER and PG_PASSWORD in .env"
    else if (unreachable(failure)) s"cannot reach Postgres at $where: `docker compose up -d`"
    else Option(failure.getMessage).flatMap(_.linesIterator.nextOption()).getOrElse(failure.toString)
}
