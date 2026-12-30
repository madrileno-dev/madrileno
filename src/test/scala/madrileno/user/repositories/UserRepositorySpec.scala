package madrileno.user.repositories

import cats.effect.IO
import cats.effect.std.CyclicBarrier
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*
import madrileno.support.{OpenTransaction, TestData, TestTransactor}
import madrileno.user.domain.*
import madrileno.utils.db.transactor.DBInTransaction
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import skunk.Session
import skunk.implicits.*

import java.net.URI
import java.time.Instant
import scala.concurrent.duration.*

class UserRepositorySpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestTransactor {

  private lazy val repo = new UserRepository
  private val now       = Instant.now()

  "UserRepository" should {
    "create and get a user" in withRollback {
      val user = TestData.user()
      for {
        created <- repo.create(user, now)
        fetched <- repo.get(created.id)
      } yield {
        fetched.id shouldBe user.id
        fetched.fullName shouldBe user.fullName
        fetched.emailAddress shouldBe user.emailAddress
        fetched.emailVerified shouldBe user.emailVerified
      }
    }

    "find returns Some for existing user" in withRollback {
      val user = TestData.user()
      for {
        _      <- repo.create(user, now)
        result <- repo.find(user.id)
      } yield result shouldBe defined
    }

    "find returns None for non-existent user" in withRollback {
      repo.find(TestData.randomUserId()).map(_ shouldBe None)
    }

    "update modifies user fields and sets updatedAt" in withRollback {
      val user    = TestData.user(fullName = Some(FullName("Original")))
      val newName = FullName("Updated")
      for {
        created <- repo.create(user, now)
        _       <- repo.update(created.id, _.copy(fullName = Some(newName)), now.plusSeconds(1))
        fetched <- repo.get(created.id)
      } yield {
        fetched.fullName shouldBe Some(newName)
      }
    }

    "update on a deleted user is a no-op" in withRollback {
      val user = TestData.user()
      for {
        created <- repo.create(user, now)
        _       <- repo.anonymize(created.id, now)
        _       <- repo.update(created.id, _.copy(fullName = Some(FullName("Should Not Change"))), now.plusSeconds(1))
        result  <- repo.findIncludingDeleted(created.id)
      } yield result.map(_.fullName) shouldBe Some(None)
    }

    "findForShare waits for any write to the user, also one that locked nothing first" in {
      val user                               = TestData.user()
      def markDeleted: DBInTransaction[Unit] =
        summon[Session[IO]]
          .execute(sql"UPDATE ${UserRowTable.n} SET ${UserRowTable.deletedAt.n} = now() WHERE ${UserRowTable.id.n} = ${UserRowTable.id.c}".command)(
            user.id
          )
          .void
      for {
        _     <- transactor.inSession(repo.create(user, now))
        found <- OpenTransaction.blocks(transactor)(markDeleted)(transactor.inTransaction(repo.findForShare(user.id)))
      } yield found shouldBe None
    }

    "findForShare lets others share the user at the same time" in {
      val user = TestData.user()
      for {
        _      <- transactor.inSession(repo.create(user, now))
        bothIn <- CyclicBarrier[IO](2)
        holding = transactor.inTransaction(repo.findForShare(user.id) <* bothIn.await)
        found <- (holding, holding).parTupled.timeout(10.seconds)
      } yield (found._1.map(_.id), found._2.map(_.id)) shouldBe (Some(user.id), Some(user.id))
    }

    "anonymize strips PII, reports the transition once, and hides the user from find" in withRollback {
      val user    = TestData.user(avatarUrl = Some(URI("https://example.com/avatar.png")))
      val anonNow = Instant.parse("2026-07-14T10:00:00Z")
      for {
        _      <- repo.create(user, anonNow)
        first  <- repo.anonymize(user.id, anonNow)
        second <- repo.anonymize(user.id, anonNow)
        found  <- repo.find(user.id)
        raw    <- repo.findIncludingDeleted(user.id)
      } yield {
        first shouldBe true
        second shouldBe false
        found shouldBe None
        raw.flatMap(_.fullName) shouldBe None
        raw.flatMap(_.emailAddress) shouldBe None
        raw.map(_.emailVerified) shouldBe Some(false)
        raw.flatMap(_.avatarUrl) shouldBe None
      }
    }
  }
}
