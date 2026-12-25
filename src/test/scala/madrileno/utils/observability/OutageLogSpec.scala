package madrileno.utils.observability

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.io.IOException
import java.util.concurrent.TimeoutException

class OutageLogSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  "OutageLog" should {
    "log the start of an outage, a new kind of error during it, and its end, once each" in {
      for {
        lines <- Ref.of[IO, List[String]](Nil)
        outage    = new OutageLog
        failed    = (error: Throwable) => outage.failed(error)(lines.update(_ :+ error.getMessage))
        recovered = outage.recovered(lines.update(_ :+ "over"))
        _ <- recovered
        _ <-
          List(new IOException("refused"), new IOException("refused again"), new TimeoutException("timeout"), new TimeoutException("timeout again"))
            .traverse_(failed)
        _      <- recovered.replicateA_(2)
        _      <- failed(new IOException("next outage"))
        logged <- lines.get
      } yield logged shouldBe List("refused", "timeout", "over", "next outage")
    }
  }
}
