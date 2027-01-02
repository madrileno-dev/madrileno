package madrileno.support

import org.scalatest.events.{TestCanceled, TestFailed}
import org.scalatest.{Args, Reporter, StatefulStatus, Status, Suite, SuiteMixin}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import scala.util.control.NonFatal
import scala.util.{Success, Try}

trait ReadableFailures extends SuiteMixin { self: Suite =>

  abstract override def run(testName: Option[String], args: Args): Status =
    try ReadableFailures.status(super.run(testName, args.copy(reporter = ReadableFailures.reporter(args.reporter))))
    catch { case NonFatal(error) => throw ReadableFailures.readable(error) }
}

object ReadableFailures {

  private def reporter(underlying: Reporter): Reporter = {
    case failed: TestFailed      => underlying(failed.copy(throwable = failed.throwable.map(readable)))
    case cancelled: TestCanceled => underlying(cancelled.copy(throwable = cancelled.throwable.map(readable)))
    case event                   => underlying(event)
  }

  private def status(underlying: Status): Status = {
    val result = new StatefulStatus
    underlying.whenCompleted { outcome =>
      underlying.unreportedException.foreach(error => result.setFailedWith(readable(error)))
      if (outcome != Success(true)) result.setFailed()
      result.setCompleted()
    }
    result
  }

  private def readable(error: Throwable): Throwable =
    if (makesTheTrip(error)) error
    else {
      val copy = new RuntimeException(s"${error.getClass.getName}: ${error.getMessage}", Option(error.getCause).map(readable).orNull)
      copy.setStackTrace(error.getStackTrace)
      copy
    }

  private def makesTheTrip(error: Throwable): Boolean = Try {
    val bytes = new ByteArrayOutputStream
    new ObjectOutputStream(bytes).writeObject(error)
    new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray)).readObject()
  }.isSuccess
}
