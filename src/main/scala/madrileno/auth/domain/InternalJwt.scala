package madrileno.auth.domain

import pl.iterators.kebs.opaque.Opaque

opaque type InternalJwt = String
object InternalJwt extends Opaque[InternalJwt, String]
