package madrileno.utils.observability

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.io.IOException
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.*

class OutageLogSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  "OutageLog" should {
    "log the start of an outage, a new kind of error during it, and its end, once each" in {
      for {
        lines <- Ref.of[IO, List[String]](Nil)
        outage    = new OutageLog
        failed    = (error: Throwable) => outage.failed(error)(lines.update(_ :+ error.getMessage))
        recovered = outage.recovered(lines.update(_ :+ "over"))
        _ <- recovered
        _ <- List(
               new IOException("refused"),
               new IOException("refused"),
               new IOException("no such column"),
               new TimeoutException("timeout"),
               new TimeoutException("timeout")
             ).traverse_(failed)
        _      <- recovered.replicateA_(2)
        _      <- failed(new IOException("next outage"))
        logged <- lines.get
      } yield logged shouldBe List("refused", "no such column", "timeout", "over", "next outage")
    }

    "say it again every five minutes while an outage lasts" in {
      val attempts = for {
        lines <- Ref.of[IO, Int](0)
        outage = new OutageLog
        _      <- (outage.failed(new IOException("refused"))(lines.update(_ + 1)) *> IO.sleep(1.second)).replicateA_(11 * 60)
        logged <- lines.get
      } yield logged
      TestControl.executeEmbed(attempts).asserting(_ shouldBe 3)
    }
  }
}
