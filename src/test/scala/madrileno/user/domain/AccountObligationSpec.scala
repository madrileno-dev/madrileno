package madrileno.user.domain

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class AccountObligationSpec extends AnyWordSpec with Matchers {

  "An account obligation" should {
    "be a kebab-case code" in {
      List("highest-bid-in-open-auction", "unpaid-invoice", "hold2").foreach(code => AccountObligation.from(code).map(_.unwrap) shouldBe Right(code))
    }

    "not be text for people, or a code in another case" in {
      List("", "You still have a bid", "unpaidInvoice", "unpaid_invoice", "auction.highest-bid", "-unpaid", "unpaid--invoice").foreach { text =>
        AccountObligation.from(text).isLeft shouldBe true
      }
    }
  }
}
