package madrileno.utils.db.transactor

import cats.effect.IO
import skunk.Transaction

import scala.annotation.implicitNotFound
import scala.util.NotGiven

@implicitNotFound(
  "A transaction is open here. This call leaves the database: it doesn't roll back, and the transaction keeps its locks and its connection until it answers. Make it before or after inTransaction, or in a task scheduled with scheduleTransactionally."
)
sealed trait NoOpenTransaction

object NoOpenTransaction {
  private object Evidence extends NoOpenTransaction

  given (using NotGiven[Transaction[IO]]): NoOpenTransaction = Evidence
}
