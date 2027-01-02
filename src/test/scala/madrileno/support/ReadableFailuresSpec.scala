package madrileno.support

import org.scalatest.events.{Event, TestCanceled, TestFailed}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.{Args, BeforeAndAfterAll, OptionValues, Reporter, Status, Suite}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

class ReadableFailuresSpec extends AnyWordSpec with Matchers with OptionValues {

  private class NeedsAnArgument(val argument: Int)
  private class Part extends NeedsAnArgument(1) with Serializable

  private class Unreadable extends RuntimeException("can't be read back", new IllegalStateException("the cause")) { val part = new Part }
  private class Unwritable extends RuntimeException("can't be written") { val thread = Thread.currentThread }

  private def afterTheTrip(error: Throwable): Try[Any] = Try {
    val bytes = new ByteArrayOutputStream
    new ObjectOutputStream(bytes).writeObject(error)
    new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)).readObject()
  }

  private def reportedBy(suite: Suite): (List[Event], Status) = {
    val events             = new AtomicReference(List.empty[Event])
    val reporter: Reporter = event => { val _ = events.updateAndGet(event :: _) }
    val status             = suite.run(None, Args(reporter))
    (events.get.reverse, status)
  }

  private def failureOf(error: Throwable): Throwable = {
    class Failing extends AnyWordSpec with ReadableFailures { "it" should { "fail" in { throw error } } }
    reportedBy(new Failing)._1.collectFirst { case failed: TestFailed => failed.throwable }.flatten.value
  }

  "A failed test" should {
    "be reported with a copy when its exception can't be read back or written" in {
      List(new Unreadable, new Unwritable).foreach { error =>
        afterTheTrip(error).isFailure shouldBe true
        val reported = failureOf(error)
        afterTheTrip(reported).isSuccess shouldBe true
        reported.getMessage shouldBe s"${error.getClass.getName}: ${error.getMessage}"
        reported.getStackTrace shouldBe error.getStackTrace
      }
    }

    "keep the cause" in {
      failureOf(new Unreadable).getCause.getMessage shouldBe "the cause"
    }

    "be reported with its own exception when that one makes the trip" in {
      val error = new IllegalStateException("plain")
      failureOf(error) should be theSameInstanceAs error
    }
  }

  "A cancelled test" should {
    "be reported with a copy too" in {
      class Cancelling extends AnyWordSpec with ReadableFailures { "it" should { "cancel" in cancel("no Docker", new Unreadable) } }
      val reported = reportedBy(new Cancelling)._1.collectFirst { case cancelled: TestCanceled => cancelled.throwable }.flatten.value
      afterTheTrip(reported).isSuccess shouldBe true
    }
  }

  "A suite" should {
    "abort with a copy when beforeAll fails" in {
      class Aborting extends AnyWordSpec with BeforeAndAfterAll with ReadableFailures {
        override protected def beforeAll(): Unit = throw new Unreadable
        "it" should { "never run" in succeed }
      }
      val thrown = the[Exception] thrownBy reportedBy(new Aborting)
      afterTheTrip(thrown).isSuccess shouldBe true
      thrown.getMessage should include("can't be read back")
    }

    "fail with a copy when afterAll fails" in {
      class Leaving extends AnyWordSpec with BeforeAndAfterAll with ReadableFailures {
        override protected def afterAll(): Unit = throw new Unreadable
        "it" should { "pass" in succeed }
      }
      val thrown = the[Exception] thrownBy reportedBy(new Leaving)._2.succeeds()
      afterTheTrip(thrown).isSuccess shouldBe true
      thrown.getMessage should include("can't be read back")
    }

    "succeed when its tests do" in {
      class Passing extends AnyWordSpec with ReadableFailures { "it" should { "pass" in succeed } }
      reportedBy(new Passing)._2.succeeds() shouldBe true
    }
  }
}
