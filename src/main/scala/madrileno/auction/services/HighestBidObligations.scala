package madrileno.auction.services

import madrileno.auction.repositories.BidRepository
import madrileno.user.domain.UserId
import madrileno.user.services.AccountObligations
import madrileno.utils.db.transactor.DB

class HighestBidObligations(bidRepository: BidRepository) extends AccountObligations {
  override def hasOpen(userId: UserId): DB[Boolean] = bidRepository.hasHighestBidInOpenAuction(userId)
}
