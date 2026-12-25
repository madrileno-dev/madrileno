package madrileno.support

import cats.effect.IO
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.{Logger, LoggerFactory}

import scala.jdk.CollectionConverters.*

object LogCapture {
  def during[A](io: IO[A]): IO[(A, List[ILoggingEvent])] = {
    val attach = IO {
      classOf[LoggerFactory].synchronized(LoggerFactory.getILoggerFactory) match {
        case context: LoggerContext =>
          val root     = context.getLogger(Logger.ROOT_LOGGER_NAME)
          val appender = new ListAppender[ILoggingEvent] {
            override def append(event: ILoggingEvent): Unit = {
              event.prepareForDeferredProcessing()
              super.append(event)
            }
          }
          appender.start()
          root.addAppender(appender)
          (root, appender)
        case other => throw new IllegalStateException(s"expected logback, found ${other.getClass.getName}")
      }
    }
    attach.bracket { case (_, appender) => io.map((_, appender.synchronized(appender.list.asScala.toList))) } { case (root, appender) =>
      IO { root.detachAppender(appender); appender.stop() }
    }
  }
}
