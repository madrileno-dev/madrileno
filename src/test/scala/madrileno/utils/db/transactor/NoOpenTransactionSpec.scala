package madrileno.utils.db.transactor

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.support.TestTransactor
import madrileno.utils.storage.{ObjectStore, StorageKey}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import scala.compiletime.testing.{Error, typeCheckErrors}

class NoOpenTransactionSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private def failures(errors: List[Error]): String = errors.map(_.message).mkString("\n")

  "A storage call" should {
    "compile outside a transaction" in {
      val errors =
        typeCheckErrors("def cleanUp(store: ObjectStore, key: StorageKey): IO[Unit] = transactor.inTransaction(IO.unit) *> store.delete(key)")
      IO.pure(failures(errors)).asserting(_ shouldBe empty)
    }

    "not compile inside a transaction" in {
      val inBlock  = typeCheckErrors("def cleanUp(store: ObjectStore, key: StorageKey): IO[Unit] = transactor.inTransaction(store.delete(key))")
      val inHelper = typeCheckErrors("def cleanUp(store: ObjectStore, key: StorageKey): DBInTransaction[Unit] = store.delete(key)")
      IO.pure(List(inBlock, inHelper).map(failures)).asserting(all(_) should include("A transaction is open here"))
    }
  }
}
