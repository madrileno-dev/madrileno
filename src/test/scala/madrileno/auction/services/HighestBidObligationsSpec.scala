package madrileno.auction.services

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{Deferred, IO}
import io.circe.Json
import madrileno.auction.domain.*
import madrileno.auction.repositories.{AuctionRepository, BidRepository}
import madrileno.support.{TestApplicationLoader, TestData}
import madrileno.user.domain.{AuthContext, User}
import org.http4s.circe.*
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{AuthScheme, Credentials, Method, Request, Response, Status, Uri}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import pl.iterators.stir.server.ToHttpRoutes
import skunk.Session
import skunk.codec.all.int4
import skunk.implicits.*

import java.time.Instant
import scala.concurrent.duration.*

class HighestBidObligationsSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestApplicationLoader {

  private lazy val auctionRepository = new AuctionRepository
  private lazy val bidRepository     = new BidRepository

  private def seedUser: IO[User] = {
    val user = TestData.user()
    application.transactor.inSession(application.userRepository.create(user, Instant.now()))
  }

  private def seedAuction(status: AuctionStatus = AuctionStatus.Open): IO[Auction] =
    seedUser.flatMap { seller =>
      val auction = TestData.auction(sellerId = seller.id, status = status)
      application.transactor.inSession(auctionRepository.save(auction)).as(auction)
    }

  private def bidOf(
    bidder: User,
    auction: Auction,
    amount: Int
  ): Bid = TestData.bid(auctionId = auction.id, bidderId = bidder.id, amount = Price(BigDecimal(amount)))

  private def send(request: Request[IO], user: User): IO[Response[IO]] =
    for {
      routes <- WebSocketBuilder2[IO].map(application.routes(_).toHttpRoutes)
      token = Credentials.Token(AuthScheme.Bearer, validJwt(AuthContext(user)))
      response <- routes.orNotFound.run(request.putHeaders(Authorization(token)))
    } yield response

  private def requestDeletion(user: User): IO[Response[IO]] =
    send(Request[IO](Method.DELETE, Uri.unsafeFromString("/v1/users/me")), user)

  private def deleteAccount(user: User): IO[Status] = requestDeletion(user).map(_.status)

  private def placeBid(
    user: User,
    auction: Auction,
    amount: Int
  ): IO[Status] =
    send(
      Request[IO](Method.POST, Uri.unsafeFromString(s"/v1/auctions/${auction.id}/bids")).withEntity(Json.obj("amount" -> Json.fromInt(amount))),
      user
    ).map(_.status)

  private def exists(user: User): IO[Boolean] =
    application.transactor.inSession(application.userRepository.find(user.id)).map(_.isDefined)

  private def lockWaiters: IO[Int] =
    application.transactor.inSession {
      summon[Session[IO]].unique(
        sql"SELECT count(*)::int4 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()".query(int4)
      )
    }

  private def awaitLockWaiter(attemptsLeft: Int = 250): IO[Unit] =
    lockWaiters.flatMap {
      case n if n > 0            => IO.unit
      case _ if attemptsLeft > 0 => IO.sleep(20.millis) *> awaitLockWaiter(attemptsLeft - 1)
      case _                     => IO.raiseError(new AssertionError("nothing ever waited for the lock on the bidder"))
    }

  "Deleting an account" should {
    "be refused while its bid leads an open auction, and work once somebody bids more" in {
      for {
        leader  <- seedUser
        rival   <- seedUser
        auction <- seedAuction()
        _       <- placeBid(leader, auction, 150)
        refused <- deleteAccount(leader)
        kept    <- exists(leader)
        _       <- placeBid(rival, auction, 250)
        deleted <- deleteAccount(leader)
        left    <- exists(leader)
      } yield (refused, kept, deleted, left) shouldBe (Status.Conflict, true, Status.NoContent, false)
    }

    "be refused with the reason" in {
      for {
        leader   <- seedUser
        auction  <- seedAuction()
        _        <- placeBid(leader, auction, 150)
        response <- requestDeletion(leader)
        body     <- response.as[Json]
      } yield body.hcursor.get[List[String]]("obligations") shouldBe Right(List("highest-bid-in-open-auction"))
    }

    "work for the winner of a closed auction" in {
      for {
        winner  <- seedUser
        auction <- seedAuction(AuctionStatus.Closed)
        _       <- application.transactor.inSession(bidRepository.save(bidOf(winner, auction, 150)))
        status  <- deleteAccount(winner)
      } yield status shouldBe Status.NoContent
    }

    "wait for a bid that is being placed, and see it" in {
      for {
        bidder    <- seedUser
        auction   <- seedAuction()
        bidPlaced <- Deferred[IO, Unit]
        commit    <- Deferred[IO, Unit]
        bidding   <- application.transactor
                     .inTransaction(bidRepository.save(bidOf(bidder, auction, 150)) *> bidPlaced.complete(()) *> commit.get)
                     .start
        _        <- bidPlaced.get
        deletion <- deleteAccount(bidder).start
        _        <- awaitLockWaiter()
        _        <- commit.complete(())
        _        <- bidding.joinWithNever
        status   <- deletion.joinWithNever
        kept     <- exists(bidder)
      } yield (status, kept) shouldBe (Status.Conflict, true)
    }

    "keep out a bid that arrives while the account is being deleted" in {
      for {
        bidder   <- seedUser
        auction  <- seedAuction()
        deleted  <- Deferred[IO, Unit]
        commit   <- Deferred[IO, Unit]
        deletion <- application.transactor
                      .inTransaction(application.userRepository.anonymize(bidder.id, Instant.now()) *> deleted.complete(()) *> commit.get)
                      .start
        _       <- deleted.get
        bidding <- placeBid(bidder, auction, 150).start
        _       <- awaitLockWaiter()
        _       <- commit.complete(())
        _       <- deletion.joinWithNever
        status  <- bidding.joinWithNever
        bids    <- application.transactor.inSession(bidRepository.countByAuction(auction.id))
      } yield (status, bids) shouldBe (Status.Unauthorized, 0L)
    }
  }
}
