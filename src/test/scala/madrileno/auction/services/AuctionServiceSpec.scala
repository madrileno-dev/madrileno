package madrileno.auction.services

import cats.effect.std.UUIDGen
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{Clock, IO}
import cats.syntax.all.*
import io.opentelemetry.api.OpenTelemetry
import madrileno.auction.domain.*
import madrileno.auction.gateways.VivinoGateway
import madrileno.auction.repositories.{AuctionRepository, BidRepository}
import madrileno.support.{OpenTransaction, TestCacheRuntime, TestData, TestFeatureFlagService, TestGivens, TestMailpit, TestTransactor}
import madrileno.user.domain.{User, UserId}
import madrileno.user.repositories.UserRepository
import madrileno.utils.events.bus.{EventBus, EventBusRuntime}
import madrileno.utils.featureflag.domain.*
import madrileno.utils.featureflag.repositories.{FeatureFlagAuditRepository, FeatureFlagRepository, RuleRepository, SegmentRepository}
import madrileno.utils.featureflag.services.{CreateFlagCommand, CreateSegmentCommand, FeatureFlagServiceLive, RuleData}
import madrileno.utils.mailer.*
import madrileno.utils.observability.TelemetryContext
import madrileno.utils.pagination.{CursorRequest, Limit, Offset, PageRequest, SortDirection}
import madrileno.utils.task.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer
import skunk.Session
import skunk.codec.all.{text, timestamptz}
import skunk.implicits.*

import java.net.URI
import java.time.Instant
import java.util.Currency
import scala.concurrent.duration.*

class AuctionServiceSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor with TestMailpit {

  private val testClock   = TestGivens.fixedClock()
  private val testUUIDGen = TestGivens.deterministicUUIDs()
  given Clock[IO]         = testClock
  given UUIDGen[IO]       = testUUIDGen
  given TelemetryContext  = TelemetryContext(Meter.noop[IO], Tracer.noop[IO], OpenTelemetry.noop())

  private lazy val userRepo    = new UserRepository
  private lazy val auctionRepo = new AuctionRepository
  private lazy val bidRepo     = new BidRepository

  private lazy val smtpSender = SmtpSender(MailerConfig(host = mailpitHost, port = mailpitSmtpPort, fromAddress = "test@example.com", tls = false))
  private lazy val scheduler  = Scheduler(transactor, SchedulerConfig(pollingInterval = 1.second))
  private lazy val client     = scheduler.client
  private lazy val mailer     = new Mailer(smtpSender, client, MailContext(baseUrl = URI("https://example.com")), TestGivens.fingerprinter)
  private val vivinoGateway: VivinoGateway     = (_, _) => IO.pure(None)
  private val eventBus: EventBus[AuctionEvent] = EventBusRuntime.local.topic[AuctionEvent]("auction_events_test", maxQueued = 64)
  private val featureFlags                     = TestFeatureFlagService.empty
  private lazy val service = new AuctionService(auctionRepo, bidRepo, userRepo, vivinoGateway, eventBus, transactor, client, mailer, featureFlags)

  private val ffEventBus: EventBus[FeatureFlagEvent] = EventBusRuntime.local.topic[FeatureFlagEvent]("ff_events_auction_test", maxQueued = 64)
  private lazy val ffRuleRepo                        = new RuleRepository
  private lazy val realFeatureFlags                  = new FeatureFlagServiceLive(
    new FeatureFlagRepository(ffRuleRepo),
    ffRuleRepo,
    new SegmentRepository,
    new FeatureFlagAuditRepository,
    TestCacheRuntime.unbounded,
    transactor,
    ffEventBus
  )

  private val eur = Currency.getInstance("EUR")

  private def withObservedEvent[A](action: IO[A]): IO[(AuctionEvent, A)] =
    eventBus.subscribeAwait
      .use { stream =>
        for {
          subFiber <- stream.take(1).compile.lastOrError.start
          result   <- action
          event    <- subFiber.joinWithNever
        } yield (event, result)
      }
      .timeout(5.seconds)

  // Service manages its own sessions/transactions, so we seed data via the transactor directly
  private def seedUser(user: User = TestData.user()): IO[User] = {
    transactor.inSession { userRepo.create(user, Instant.now()) }
  }

  private def createAuctionOrFail(command: CreateAuctionCommand): IO[AuctionView] = {
    service.createAuction(command).map {
      case CreateAuctionResult.Created(view) => view
      case other                             => fail(s"Expected Created, got $other")
    }
  }

  // Seed an auction in an arbitrary state (past endsAt, etc.) directly through the repository,
  // bypassing Auction.open domain guards. Needed to set up closeExpiredAuctionsTask scenarios.
  private def seedAuction(auction: Auction): IO[Auction] = {
    transactor.inSession { auctionRepo.save(auction).as(auction) }
  }

  // Use testClock.now so temporal relationships stay consistent with what the service observes via Clock[IO]
  private def createCommand(
    sellerId: UserId,
    startsAt: Instant = testClock.now.minusSeconds(60),
    endsAt: Instant = testClock.now.plusSeconds(3600)
  ) = CreateAuctionCommand(
    sellerId = sellerId,
    wineName = WineName("Château Margaux"),
    vintage = Some(Vintage(2015)),
    color = WineColor.Red,
    region = Region("Bordeaux"),
    appellation = Appellation("Margaux"),
    producerName = ProducerName("Château Margaux"),
    bottleSize = BottleSize.Standard,
    bottleCount = BottleCount(1),
    description = Some(Description("A fine Bordeaux")),
    startingPrice = Price(BigDecimal(100)),
    currency = eur,
    startsAt = startsAt,
    endsAt = endsAt
  )

  "AuctionService" should {
    "create an auction" in {
      for {
        seller  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
      } yield {
        auction.sellerId shouldBe seller.id
        auction.wineName shouldBe WineName("Château Margaux")
        auction.status shouldBe AuctionStatus.Open
        auction.currentPrice shouldBe Price(BigDecimal(100))
        auction.currency shouldBe eur
      }
    }

    "get an auction by id" in {
      for {
        seller  <- seedUser()
        created <- createAuctionOrFail(createCommand(seller.id))
        found   <- service.getAuction(created.id)
      } yield {
        found shouldBe defined
        found.get.id shouldBe created.id
      }
    }

    "return None for non-existent auction" in {
      service.getAuction(TestData.randomAuctionId()).map(_ shouldBe None)
    }

    "get an NV auction (vintage = None) round-trip" in {
      for {
        seller  <- seedUser()
        created <- createAuctionOrFail(createCommand(seller.id).copy(vintage = None))
        found   <- service.getAuction(created.id)
      } yield {
        found shouldBe defined
        found.get.vintage shouldBe None
      }
    }

    "populate the auction with a rating when the gateway returns one (ratings on by default)" in {
      val ratedGateway: VivinoGateway = (_, _) => IO.pure(Some(VivinoRating(Rating(BigDecimal(4.7)), RatingsCount(12345))))
      val ratedService = new AuctionService(auctionRepo, bidRepo, userRepo, ratedGateway, eventBus, transactor, client, mailer, featureFlags)
      for {
        seller  <- seedUser()
        created <- createAuctionOrFail(createCommand(seller.id))
        found   <- ratedService.getAuction(created.id)
      } yield {
        found.flatMap(_.rating).map(_.rating.unwrap) shouldBe Some(BigDecimal(4.7))
        found.flatMap(_.rating).map(_.ratingsCount.unwrap) shouldBe Some(12345)
      }
    }

    "skip the ratings gateway when auction.show-wine-ratings is off" in {
      val ratedGateway: VivinoGateway = (_, _) => IO.pure(Some(VivinoRating(Rating(BigDecimal(4.7)), RatingsCount(12345))))
      val gatedService                = new AuctionService(
        auctionRepo,
        bidRepo,
        userRepo,
        ratedGateway,
        eventBus,
        transactor,
        client,
        mailer,
        TestFeatureFlagService(FlagKey("auction.show-wine-ratings") -> FlagVariant.BoolVariant(false))
      )
      for {
        seller  <- seedUser()
        created <- createAuctionOrFail(createCommand(seller.id))
        found   <- gatedService.getAuction(created.id)
      } yield found.flatMap(_.rating) shouldBe None
    }

    "not open an auction for a seller whose account is being deleted" in {
      for {
        seller <- seedUser()
        result <-
          OpenTransaction.blocks(transactor)(userRepo.anonymize(seller.id, Instant.now()).void)(service.createAuction(createCommand(seller.id)))
        open <- transactor.inSession(auctionRepo.listOpenBySeller(seller.id))
      } yield {
        result shouldBe CreateAuctionResult.SellerNotFound
        open shouldBe empty
      }
    }

    "publish AuctionCreated when createAuction succeeds" in {
      withObservedEvent(seedUser().flatMap(seller => createAuctionOrFail(createCommand(seller.id)))).map { case (event, auction) =>
        event shouldBe a[AuctionEvent.AuctionCreated]
        event.auctionId shouldBe auction.id
      }
    }

    "publish BidPlaced when a bid is accepted" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        out     <- withObservedEvent(service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150)))))
      } yield {
        out._1 shouldBe a[AuctionEvent.BidPlaced]
        out._1.auctionId shouldBe auction.id
      }
    }

    "publish AuctionCancelled when the seller cancels" in {
      for {
        seller  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        out     <- withObservedEvent(service.cancelAuction(CancelAuctionCommand(auction.id, seller.id)))
      } yield {
        out._1 shouldBe a[AuctionEvent.AuctionCancelled]
        out._1.auctionId shouldBe auction.id
      }
    }

    "list auctions with filter" in {
      for {
        seller <- seedUser()
        a1     <- createAuctionOrFail(createCommand(seller.id))
        _      <- service.cancelAuction(CancelAuctionCommand(a1.id, seller.id))
        a2     <- createAuctionOrFail(createCommand(seller.id))
        open   <- service.listAuctions(ListAuctionsFilter(status = Some(AuctionStatus.Open)))
      } yield {
        open.items.map(_.id) should contain(a2.id)
      }
    }

    "paginate and sort auctions" in {
      val seller = TestData.user()
      val older  = TestData.auction(sellerId = seller.id, createdAt = Instant.parse("2026-01-01T00:00:00Z"))
      val middle = TestData.auction(sellerId = seller.id, createdAt = Instant.parse("2026-02-01T00:00:00Z"))
      val newer  = TestData.auction(sellerId = seller.id, createdAt = Instant.parse("2026-03-01T00:00:00Z"))
      def page(
        limit: Int,
        offset: Int,
        dir: SortDirection
      ) =
        ListAuctionsFilter(sellerId = Some(seller.id), page = PageRequest(Limit(limit), Offset(offset), AuctionSortField.CreatedAt, dir))
      for {
        _     <- seedUser(seller)
        _     <- transactor.inSession(auctionRepo.save(older) *> auctionRepo.save(middle) *> auctionRepo.save(newer))
        page1 <- service.listAuctions(page(2, 0, SortDirection.Desc))
        page2 <- service.listAuctions(page(2, 2, SortDirection.Desc))
        asc   <- service.listAuctions(page(2, 0, SortDirection.Asc))
      } yield {
        page1.total shouldBe 3L
        page1.limit shouldBe 2
        page1.offset shouldBe 0
        page1.items.map(_.id) shouldBe List(newer.id, middle.id)
        page2.items.map(_.id) shouldBe List(older.id)
        asc.items.map(_.id) shouldBe List(older.id, middle.id)
      }
    }

    "list bids newest-first with per-auction bidder pseudonyms" in {
      for {
        seller  <- seedUser()
        bidderA <- seedUser()
        bidderB <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- transactor.inSession {
               bidRepo.save(
                 TestData.bid(
                   auctionId = auction.id,
                   bidderId = bidderA.id,
                   amount = Price(BigDecimal(110)),
                   createdAt = Instant.parse("2026-01-01T00:00:01Z")
                 )
               ) *>
                 bidRepo.save(
                   TestData.bid(
                     auctionId = auction.id,
                     bidderId = bidderB.id,
                     amount = Price(BigDecimal(120)),
                     createdAt = Instant.parse("2026-01-01T00:00:02Z")
                   )
                 ) *>
                 bidRepo.save(
                   TestData.bid(
                     auctionId = auction.id,
                     bidderId = bidderA.id,
                     amount = Price(BigDecimal(130)),
                     createdAt = Instant.parse("2026-01-01T00:00:03Z")
                   )
                 )
             }
        bids <- service.listBids(auction.id, CursorRequest.first())
      } yield {
        bids shouldBe defined
        val page = bids.get
        page.items.map(_.amount.unwrap) shouldBe List(BigDecimal(130), BigDecimal(120), BigDecimal(110))
        val refs = page.items.map(_.bidderRef)
        refs(0) shouldBe refs(2)
        refs(0) should not be refs(1)
        page.items.map(_.currency).toSet shouldBe Set(eur)
        page.hasMore shouldBe false
      }
    }

    "page bids by cursor, keeping bidder pseudonyms stable across pages" in {
      for {
        seller  <- seedUser()
        bidderA <- seedUser()
        bidderB <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- transactor.inSession {
               bidRepo.save(
                 TestData.bid(
                   auctionId = auction.id,
                   bidderId = bidderA.id,
                   amount = Price(BigDecimal(110)),
                   createdAt = Instant.parse("2026-01-01T00:00:01Z")
                 )
               ) *>
                 bidRepo.save(
                   TestData.bid(
                     auctionId = auction.id,
                     bidderId = bidderB.id,
                     amount = Price(BigDecimal(120)),
                     createdAt = Instant.parse("2026-01-01T00:00:02Z")
                   )
                 ) *>
                 bidRepo.save(
                   TestData.bid(
                     auctionId = auction.id,
                     bidderId = bidderA.id,
                     amount = Price(BigDecimal(130)),
                     createdAt = Instant.parse("2026-01-01T00:00:03Z")
                   )
                 )
             }
        page1 <- service.listBids(auction.id, CursorRequest(Limit(2), None))
        p1   = page1.get
        last = p1.items.last
        page2 <- service.listBids(auction.id, CursorRequest(Limit(2), Some(last.id)))
        p2 = page2.get
      } yield {
        p1.items.map(_.amount.unwrap) shouldBe List(BigDecimal(130), BigDecimal(120))
        p1.hasMore shouldBe true
        p2.items.map(_.amount.unwrap) shouldBe List(BigDecimal(110))
        p2.hasMore shouldBe false
        p1.items.head.bidderRef shouldBe p2.items.head.bidderRef
        p1.items.head.bidderRef should not be p1.items(1).bidderRef
      }
    }

    "return None for listBids on a non-existent auction" in {
      service.listBids(TestData.randomAuctionId(), CursorRequest.first()).map(_ shouldBe None)
    }

    "place a bid on an open auction" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150))))
      } yield {
        result shouldBe a[PlaceBidResult.BidPlaced]
        val bid = result.asInstanceOf[PlaceBidResult.BidPlaced].bid // scalafix:ok DisableSyntax.asInstanceOf
        bid.amount shouldBe Price(BigDecimal(150))
        bid.bidderId shouldBe bidder.id
      }
    }

    "enforce a minimum increment driven by the auction.min-bid-increment-pct flag" in {
      val flagged = new AuctionService(
        auctionRepo,
        bidRepo,
        userRepo,
        vivinoGateway,
        eventBus,
        transactor,
        client,
        mailer,
        TestFeatureFlagService(FlagKey("auction.min-bid-increment-pct") -> FlagVariant.IntVariant(5))
      )
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        tooLow  <- flagged.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(104))))
        placed  <- flagged.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(106))))
      } yield {
        tooLow shouldBe a[PlaceBidResult.BidTooLow]
        placed shouldBe a[PlaceBidResult.BidPlaced]
      }
    }

    "apply the increment only to wines matched by a real wine-region segment (engine + DB)" in {
      val flagged = new AuctionService(auctionRepo, bidRepo, userRepo, vivinoGateway, eventBus, transactor, client, mailer, realFeatureFlags)
      for {
        _ <- realFeatureFlags.createSegment(
               CreateSegmentCommand(
                 SegmentName("premium-wines"),
                 FlagDescription(""),
                 List(RuleCondition.StringEquals(AttributeName("wine-region"), "Bordeaux"))
               )
             )
        _ <- realFeatureFlags.createFlag(
               CreateFlagCommand(
                 FlagKey("auction.min-bid-increment-pct"),
                 FlagDescription(""),
                 enabled = true,
                 FlagVariant.IntVariant(0),
                 clientExposed = false,
                 List(
                   RuleData(
                     RulePosition(0),
                     FlagDescription(""),
                     List(RuleCondition.SegmentMatch(SegmentName("premium-wines"))),
                     RuleOutcome.FixedValue(FlagVariant.IntVariant(5))
                   )
                 ),
                 Actor("test")
               )
             )
        seller   <- seedUser()
        bidder   <- seedUser()
        bordeaux <- createAuctionOrFail(createCommand(seller.id))
        napa     <- createAuctionOrFail(createCommand(seller.id).copy(region = Region("Napa")))
        tooLow   <- flagged.placeBid(PlaceBidCommand(bordeaux.id, bidder.id, Price(BigDecimal(104))))
        atFloor  <- flagged.placeBid(PlaceBidCommand(bordeaux.id, bidder.id, Price(BigDecimal(105))))
        napaBid  <- flagged.placeBid(PlaceBidCommand(napa.id, bidder.id, Price(BigDecimal(101))))
      } yield {
        tooLow shouldBe a[PlaceBidResult.BidTooLow]
        atFloor shouldBe a[PlaceBidResult.BidPlaced]
        napaBid shouldBe a[PlaceBidResult.BidPlaced]
      }
    }

    "reject bid lower than starting price" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(50))))
      } yield result shouldBe a[PlaceBidResult.BidTooLow]
    }

    "reject bid equal to current highest" in {
      for {
        seller  <- seedUser()
        bidder1 <- seedUser()
        bidder2 <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- service.placeBid(PlaceBidCommand(auction.id, bidder1.id, Price(BigDecimal(200))))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder2.id, Price(BigDecimal(200))))
      } yield result shouldBe a[PlaceBidResult.BidTooLow]
    }

    "reject bid on non-existent auction" in {
      for {
        bidder <- seedUser()
        result <- service.placeBid(PlaceBidCommand(TestData.randomAuctionId(), bidder.id, Price(BigDecimal(150))))
      } yield result shouldBe PlaceBidResult.AuctionNotFound
    }

    "reject bid on cancelled auction" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- service.cancelAuction(CancelAuctionCommand(auction.id, seller.id))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150))))
      } yield result shouldBe PlaceBidResult.AuctionNotOpen
    }

    "reject bid on own auction" in {
      for {
        seller  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        result  <- service.placeBid(PlaceBidCommand(auction.id, seller.id, Price(BigDecimal(150))))
      } yield result shouldBe PlaceBidResult.CannotBidOnOwnAuction
    }

    "reject bid before auction starts" in {
      for {
        seller <- seedUser()
        bidder <- seedUser()
        cmd = createCommand(seller.id).copy(startsAt = testClock.now.plusSeconds(600))
        auction <- createAuctionOrFail(cmd)
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150))))
      } yield result shouldBe PlaceBidResult.AuctionNotStarted
    }

    "reject second bid from the current highest bidder" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150))))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(200))))
      } yield result shouldBe PlaceBidResult.AlreadyHighestBidder
    }

    "reject auction creation with invalid window (endsAt <= startsAt)" in {
      for {
        seller <- seedUser()
        now = testClock.now
        cmd = createCommand(seller.id).copy(startsAt = now.plusSeconds(10), endsAt = now.plusSeconds(10))
        result <- service.createAuction(cmd)
      } yield result shouldBe CreateAuctionResult.InvalidWindow
    }

    "send outbid email to the previous highest bidder" in {
      scheduler
        .run(oneTimeTasks = List(mailer.sendMailTask))
        .use { _ =>
          for {
            _       <- clearMailpit()
            seller  <- seedUser()
            bidder1 <- seedUser()
            bidder2 <- seedUser()
            bidder1Email = bidder1.emailAddress.get.toString
            auction <- createAuctionOrFail(createCommand(seller.id))
            _       <- service.placeBid(PlaceBidCommand(auction.id, bidder1.id, Price(BigDecimal(150))))
            _       <- service.placeBid(PlaceBidCommand(auction.id, bidder2.id, Price(BigDecimal(250))))
            mails   <- waitForMail(_.exists(m => m.to.exists(_.address == bidder1Email) && m.subject.contains("outbid")))
          } yield (mails, bidder1Email)
        }
        .map { case (messages, bidder1Email) =>
          val forBidder1 = messages.filter(_.to.exists(_.address == bidder1Email))
          forBidder1.size shouldBe 1
          forBidder1.head.subject should (include("outbid") and include("Château Margaux"))
        }
    }

    "update current price after bid" in {
      for {
        seller  <- seedUser()
        bidder  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(250))))
        found   <- service.getAuction(auction.id)
      } yield {
        found shouldBe defined
        found.get.currentPrice shouldBe Price(BigDecimal(250))
      }
    }

    "cancel an auction" in {
      for {
        seller  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        result  <- service.cancelAuction(CancelAuctionCommand(auction.id, seller.id))
        found   <- service.getAuction(auction.id)
      } yield {
        result shouldBe a[CancelAuctionResult.Cancelled]
        found shouldBe defined
        found.get.status shouldBe AuctionStatus.Cancelled
      }
    }

    "reject cancel from non-owner" in {
      for {
        seller  <- seedUser()
        other   <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        result  <- service.cancelAuction(CancelAuctionCommand(auction.id, other.id))
      } yield result shouldBe CancelAuctionResult.NotOwner
    }

    "reject cancel of already cancelled auction" in {
      for {
        seller  <- seedUser()
        auction <- createAuctionOrFail(createCommand(seller.id))
        _       <- service.cancelAuction(CancelAuctionCommand(auction.id, seller.id))
        result  <- service.cancelAuction(CancelAuctionCommand(auction.id, seller.id))
      } yield result shouldBe CancelAuctionResult.AuctionNotOpen
    }

    "reject cancel of auction that has already ended (before closer catches up)" in {
      for {
        seller <- seedUser()
        past = testClock.now.minusSeconds(60)
        auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
        result  <- service.cancelAuction(CancelAuctionCommand(auction.id, seller.id))
      } yield result shouldBe CancelAuctionResult.AuctionEnded
    }

    "reject bid on auction that has already ended (before closer catches up)" in {
      for {
        seller <- seedUser()
        bidder <- seedUser()
        past = testClock.now.minusSeconds(60)
        auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
        result  <- service.placeBid(PlaceBidCommand(auction.id, bidder.id, Price(BigDecimal(150))))
      } yield result shouldBe PlaceBidResult.AuctionEnded
    }
  }

  "closeExpiredAuctionsTask" should {
    lazy val task = service.closeExpiredAuctionsTask

    def closingRows(auctions: Auction*): IO[List[(String, Instant)]] =
      transactor
        .inSession {
          summon[Session[IO]].execute(
            sql"SELECT task_instance, next_execution FROM scheduled_task WHERE task_name = 'close-auction'".query(text *: timestamptz)
          )
        }
        .map(_.collect { case (instance, next) if auctions.exists(_.id.toString == instance) => (instance, next.toInstant) })

    def untilClosed(auction: Auction): IO[Unit] =
      service
        .getAuction(auction.id)
        .flatMap(found => if (found.exists(_.status == AuctionStatus.Closed)) IO.unit else IO.sleep(100.millis) *> untilClosed(auction))
        .timeout(10.seconds)

    "give every expired auction a task of its own" in {
      val past = testClock.now.minusSeconds(60)
      for {
        seller   <- seedUser()
        auctions <- List.fill(2)(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past)).traverse(seedAuction)
        _        <- task.execution(task)
        rows     <- closingRows(auctions*)
      } yield rows.map(_._1) should contain theSameElementsAs auctions.map(_.id.toString)
    }

    "leave the retry time of an auction that failed to close alone" in {
      val past    = testClock.now.minusSeconds(60)
      val retryAt = Instant.parse("2100-01-01T00:00:00Z")
      for {
        seller  <- seedUser()
        auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
        _       <- transactor.inSession(client.schedule(service.closeAuctionTask.instance(auction.id.toString, auction.id, at = Some(retryAt))))
        _       <- task.execution(task)
        rows    <- closingRows(auction)
      } yield rows shouldBe List((auction.id.toString, retryAt))
    }

    "close an auction past its endsAt" in {
      for {
        seller <- seedUser()
        past = testClock.now.minusSeconds(60)
        auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
        _       <- task.execution(task)
        _       <- scheduler.run(oneTimeTasks = List(service.closeAuctionTask)).surround(untilClosed(auction))
      } yield succeed
    }

    "leave non-expired auctions open" in {
      for {
        seller <- seedUser()
        future = testClock.now.plusSeconds(3600)
        auction <- createAuctionOrFail(createCommand(seller.id, endsAt = future))
        _       <- task.execution(task)
        found   <- service.getAuction(auction.id)
      } yield {
        found shouldBe defined
        found.get.status shouldBe AuctionStatus.Open
      }
    }

    "notify seller and winner when auction with bids closes" in {
      scheduler
        .run(oneTimeTasks = List(mailer.sendMailTask, service.closeAuctionTask))
        .use { _ =>
          for {
            _      <- clearMailpit()
            seller <- seedUser()
            winner <- seedUser()
            sellerEmail = seller.emailAddress.get.toString
            winnerEmail = winner.emailAddress.get.toString
            past        = testClock.now.minusSeconds(60)
            auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
            _ <- transactor.inSession { bidRepo.save(TestData.bid(auctionId = auction.id, bidderId = winner.id, amount = Price(BigDecimal(200)))) }
            _ <- task.execution(task)
            mails <- waitForMail { ms =>
                       ms.exists(_.to.exists(_.address == sellerEmail)) && ms.exists(_.to.exists(_.address == winnerEmail))
                     }
          } yield (mails, sellerEmail, winnerEmail)
        }
        .map { case (messages, sellerEmail, winnerEmail) =>
          val forSeller = messages.filter(_.to.exists(_.address == sellerEmail))
          val forWinner = messages.filter(_.to.exists(_.address == winnerEmail))
          forSeller.size shouldBe 1
          forSeller.head.subject should include("Auction closed")
          forWinner.size shouldBe 1
          forWinner.head.subject should include("Auction closed")
        }
    }

    "notify only seller when auction with no bids closes" in {
      scheduler
        .run(oneTimeTasks = List(mailer.sendMailTask, service.closeAuctionTask))
        .use { _ =>
          for {
            _      <- clearMailpit()
            seller <- seedUser()
            sellerEmail = seller.emailAddress.get.toString
            past        = testClock.now.minusSeconds(60)
            auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
            _       <- task.execution(task)
            mails   <- waitForMail(_.exists(m => m.to.exists(_.address == sellerEmail)))
            _       <- service.getAuction(auction.id)
          } yield (mails, sellerEmail)
        }
        .map { case (messages, sellerEmail) =>
          val forThisSeller = messages.filter(_.to.exists(_.address == sellerEmail))
          forThisSeller.size shouldBe 1
          forThisSeller.head.subject should include("Auction closed")
        }
    }

    "be idempotent — closing an already closed auction is a no-op" in {
      val past = testClock.now.minusSeconds(60)
      for {
        seller  <- seedUser()
        auction <- seedAuction(TestData.auction(sellerId = seller.id, startsAt = past.minusSeconds(120), endsAt = past))
        closing = service.closeAuctionTask.instance(auction.id.toString, auction.id)
        (first, _) <- withObservedEvent(closing.execution(closing))
        _          <- closing.execution(closing)
        found      <- service.getAuction(auction.id)
      } yield {
        first shouldBe a[AuctionEvent.AuctionClosed]
        found.map(_.status) shouldBe Some(AuctionStatus.Closed)
      }
    }
  }
}
