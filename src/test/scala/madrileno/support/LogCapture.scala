package madrileno.support

import cats.effect.{IO, Resource}
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import org.slf4j.{Logger, LoggerFactory}

import java.util.concurrent.{ConcurrentLinkedQueue, CopyOnWriteArrayList}
import scala.jdk.CollectionConverters.*

final class LogCapture extends UnsynchronizedAppenderBase[ILoggingEvent] {
  override protected def append(event: ILoggingEvent): Unit =
    if (!LogCapture.recordings.isEmpty) {
      event.prepareForDeferredProcessing()
      LogCapture.recordings.forEach(recording => { val _ = recording.add(event) })
    }
}

object LogCapture {
  private val recordings = new CopyOnWriteArrayList[ConcurrentLinkedQueue[ILoggingEvent]]

  def recording: Resource[IO, IO[List[ILoggingEvent]]] =
    Resource
      .make(requireAppender *> IO { val events = new ConcurrentLinkedQueue[ILoggingEvent]; recordings.add(events); events })(events =>
        IO(recordings.remove(events)).void
      )
      .map(events => IO(events.asScala.toList))

  def during[A](io: IO[A]): IO[(A, List[ILoggingEvent])] = recording.use(logged => io.flatMap(result => logged.map((result, _))))

  private def requireAppender: IO[Unit] = IO {
    classOf[LoggerFactory].synchronized(LoggerFactory.getILoggerFactory) match {
      case context: LoggerContext if Option(context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("Capture")).isDefined => ()
      case _ => throw new IllegalStateException("logback-test.xml has no appender named Capture on its root logger")
    }
  }
}
