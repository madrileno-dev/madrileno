package madrileno.auction.services

import madrileno.auction.repositories.BidRepository
import madrileno.auction.services.HighestBidObligations.HighestBid
import madrileno.user.domain.{AccountObligation, UserId}
import madrileno.user.services.AccountObligations
import madrileno.utils.db.transactor.DB

class HighestBidObligations(bidRepository: BidRepository) extends AccountObligations {
  override def open(userId: UserId): DB[List[AccountObligation]] =
    bidRepository.hasHighestBidInOpenAuction(userId).map(Option.when(_)(HighestBid).toList)
}

object HighestBidObligations {
  private val HighestBid = AccountObligation("highest-bid-in-open-auction")
}
