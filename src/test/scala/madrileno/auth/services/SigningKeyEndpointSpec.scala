package madrileno.auth.services

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.{ResponseStub, StubBody, WebSocketStreamBackendStub}
import sttp.client4.{Response, UriContext}
import sttp.model.StatusCode

import java.io.IOException
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.*

class SigningKeyEndpointSpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  private final case class Outcome(
    result: Either[Throwable, Map[String, String]],
    calls: Int,
    elapsed: FiniteDuration)

  private def fetch(answers: IO[Response[StubBody]]*): IO[Outcome] =
    TestControl.executeEmbed(for {
      calls <- Ref.of[IO, Int](0)
      http = WebSocketStreamBackendStub[IO, Fs2Streams[IO]](new CatsMonadAsyncError[IO]()).whenAnyRequest
               .thenRespondF(_ => calls.getAndUpdate(_ + 1).flatMap(n => answers.lift(n).getOrElse(answers.last)))
      (elapsed, result) <- SigningKeyEndpoint.get[Map[String, String]](uri"https://keys.example.com", http).map(_._1).attempt.timed
      n                 <- calls.get
    } yield Outcome(result, n, elapsed))

  private def answer(body: String, status: StatusCode = StatusCode.Ok): IO[Response[StubBody]] = IO.pure(ResponseStub.adjust(body, status))

  "get" should {
    "recover from a refused connection and a 503" in {
      fetch(IO.raiseError(new IOException("reset")), answer("busy", StatusCode.ServiceUnavailable), answer("""{"a":"b"}""")).asserting { outcome =>
        (outcome.result, outcome.calls) shouldBe (Right(Map("a" -> "b")), 3)
      }
    }

    "give up on an endpoint that never answers after three attempts of 3 seconds" in {
      fetch(IO.never).asserting { outcome =>
        outcome.result.left.map(_.getClass) shouldBe Left(classOf[TimeoutException])
        outcome.calls shouldBe 3
        outcome.elapsed should be < 10.seconds
      }
    }

    "not repeat a call that would fail the same way" in {
      for {
        missing    <- fetch(answer("no such page", StatusCode.NotFound))
        unreadable <- fetch(answer("<html>"))
      } yield List(missing, unreadable).map(outcome => (outcome.result.isLeft, outcome.calls)) shouldBe List((true, 1), (true, 1))
    }
  }
}
