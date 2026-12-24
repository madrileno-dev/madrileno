package madrileno.utils.db.transactor

import cats.effect.IO
import skunk.Session

import scala.annotation.implicitNotFound
import scala.util.NotGiven

@implicitNotFound(
  "A session is already open here. Run the operation in it, without another inSession or inTransaction: a second session is a second connection, and it commits on its own."
)
sealed trait NoOpenSession

object NoOpenSession {
  private object Evidence extends NoOpenSession

  given (using NotGiven[Session[IO]]): NoOpenSession = Evidence
}
