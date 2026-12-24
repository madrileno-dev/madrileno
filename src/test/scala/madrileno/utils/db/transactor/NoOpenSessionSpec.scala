package madrileno.utils.db.transactor

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.TestTransactor
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import scala.compiletime.testing.{Error, typeCheckErrors}

class NoOpenSessionSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private def failures(errors: List[Error]): String = errors.map(_.message).mkString("\n")

  private val alreadyOpen = "A session is already open here"

  "A session" should {
    "open where none is open" in {
      (transactor.inSession(IO.unit) *> transactor.inTransaction(IO.unit)).assertNoException
    }

    "not open inside another session or transaction" in {
      failures(typeCheckErrors("transactor.inSession(transactor.inSession(IO.unit))")) should include(alreadyOpen)
      failures(typeCheckErrors("transactor.inSession(transactor.inTransaction(IO.unit))")) should include(alreadyOpen)
      failures(typeCheckErrors("transactor.inTransaction(transactor.inSession(IO.unit))")) should include(alreadyOpen)
      failures(typeCheckErrors("transactor.inTransaction(transactor.inNewConnection(IO.unit))")) should include(alreadyOpen)
    }

    "not open inside an operation that takes one" in {
      failures(typeCheckErrors("def operation: DB[Unit] = transactor.inSession(IO.unit)")) should include(alreadyOpen)
      failures(typeCheckErrors("def operation: DBInTransaction[Unit] = transactor.inSession(IO.unit)")) should include(alreadyOpen)
    }
  }
}
