package madrileno.utils.featureflag.domain

import madrileno.utils.events.{EventCodec, given}

enum FeatureFlagEvent derives EventCodec {
  case Invalidated(flagKey: FlagKey) extends FeatureFlagEvent
  case SegmentsChanged               extends FeatureFlagEvent
}
