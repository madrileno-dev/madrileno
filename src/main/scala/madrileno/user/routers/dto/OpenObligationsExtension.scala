package madrileno.user.routers.dto

import madrileno.user.domain.AccountObligation
import madrileno.utils.json.JsonProtocol.*

final case class OpenObligationsExtension(obligations: List[AccountObligation]) derives Encoder.AsObject, Decoder
