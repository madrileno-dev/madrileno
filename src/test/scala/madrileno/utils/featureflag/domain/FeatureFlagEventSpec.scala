package madrileno.utils.featureflag.domain

import madrileno.utils.events.EventCodec
import madrileno.utils.observability.Masking
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class FeatureFlagEventSpec extends AnyWordSpec with Matchers {

  "FeatureFlagEvent" should {
    "say on spans and in logs which flag changed" in {
      val event = EventCodec[FeatureFlagEvent].encode(FeatureFlagEvent.Invalidated(FlagKey("new-checkout")))
      Masking.default.json(event).noSpaces should include("new-checkout")
    }
  }
}
