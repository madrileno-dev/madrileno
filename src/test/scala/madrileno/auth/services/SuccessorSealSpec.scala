package madrileno.auth.services

import cats.effect.IO
import cats.effect.std.SecureRandom
import cats.effect.testing.scalatest.AsyncIOSpec
import madrileno.auth.domain.SealedRefreshTokenSecret
import madrileno.support.{TestData, TestGivens}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

class SuccessorSealSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {
  private given SecureRandom[IO] = TestGivens.secureRandom

  "SuccessorSeal" should {
    "seal a successor so that only the presented secret opens it" in {
      val presented = TestData.refreshTokenSecret()
      val successor = TestData.refreshTokenSecret()
      val other     = TestData.refreshTokenSecret()

      SuccessorSeal.seal(presented, successor).asserting { box =>
        SuccessorSeal.open(presented, box) shouldBe Some(successor)
        SuccessorSeal.open(other, box) shouldBe None
        box.unwrap should not include successor.unwrap
        SuccessorSeal.open(presented, SealedRefreshTokenSecret("not-a-box")) shouldBe None
      }
    }

    "seal the same successor differently each time" in {
      val presented = TestData.refreshTokenSecret()
      val successor = TestData.refreshTokenSecret()

      (for {
        first  <- SuccessorSeal.seal(presented, successor)
        second <- SuccessorSeal.seal(presented, successor)
      } yield (first, second)).asserting { case (first, second) =>
        first should not be second
        SuccessorSeal.open(presented, second) shouldBe Some(successor)
      }
    }
  }
}
