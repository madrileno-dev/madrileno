package madrileno.utils.observability

import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

class LogFieldsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  private val user = Map("user_id" -> "u1")

  "LogFields" should {
    "hold the fields inside the scope and leave nothing behind" in {
      (for {
        fields <- LogFields.create
        inside <- fields.scope(user)(fields.current)
        _      <- fields.scope(user)(IO.raiseError(new RuntimeException("boom"))).attempt
        after  <- fields.current
      } yield (inside, after)).asserting(_ shouldBe (user, Map.empty))
    }

    "reach a fiber started inside the scope" in {
      LogFields.create
        .flatMap(fields => fields.scope(user)(fields.current.start.flatMap(_.joinWithNever)))
        .asserting(_ shouldBe user)
    }

    "replace the fields of an outer scope" in {
      LogFields.create
        .flatMap(fields => fields.scope(user)(fields.scope(Map.empty)(fields.current)))
        .asserting(_ shouldBe Map.empty)
    }
  }
}
