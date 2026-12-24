package madrileno.user.domain

import io.circe.parser.parse
import madrileno.utils.events.outbox.DomainEventDescriptor
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import java.util.UUID

class UserAccountDeletedSpec extends AnyWordSpec with Matchers {

  private val descriptor = summon[DomainEventDescriptor[UserAccountDeleted]]

  "user-account-deleted.v1" should {
    "decode the payloads already stored in domain_event" in {
      val stored = """{"userId": "0190a5b0-7c1e-7d3a-9f42-6b1d2c3e4f50"}"""
      val event  = UserAccountDeleted(UserId(UUID.fromString("0190a5b0-7c1e-7d3a-9f42-6b1d2c3e4f50")))

      descriptor.eventType shouldBe "user-account-deleted.v1"
      parse(stored).flatMap(descriptor.codec.decode) shouldBe Right(event)
    }
  }
}
