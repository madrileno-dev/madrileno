package madrileno.sourcechecks

import cats.syntax.all.*
import io.circe.Json
import io.circe.parser.parse
import madrileno.utils.events.outbox.DomainEventDescriptor
import org.reflections.Reflections
import org.reflections.scanners.Scanners

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.util.Using

private[sourcechecks] object EventSamples {
  val digest: String = SourcesDigest.value

  private val Folder      = "src/test/resources/domain-events"
  private val Extension   = ".json"
  private val rootPackage = classOf[ParsedSource].getPackageName.split('.').dropRight(1).mkString(".")

  lazy val declared: List[DomainEventDescriptor[?]] = declaredNextTo(classOf[DomainEventDescriptor[?]])

  lazy val stored: Map[String, String] = {
    val folder = Paths.get(Folder)
    val files  = if (Files.isDirectory(folder)) Using.resource(Files.list(folder))(_.iterator.asScala.toList) else List.empty[Path]
    files.filter(_.toString.endsWith(Extension)).map(file => file.getFileName.toString.stripSuffix(Extension) -> Files.readString(file)).toMap
  }

  def declaredNextTo(neighbour: Class[?]): List[DomainEventDescriptor[?]] =
    new Reflections(rootPackage, Scanners.MethodsReturn)
      .getMethodsReturn(classOf[DomainEventDescriptor[?]])
      .asScala
      .toList
      .filter(method => method.getParameterCount == 0 && locationOf(method.getDeclaringClass) == locationOf(neighbour))
      .flatMap { method =>
        val declaring = method.getDeclaringClass
        declaring.getFields.find(_.getName == "MODULE$").map(module => method.invoke(module.get(declaring)))
      }
      .collect { case descriptor: DomainEventDescriptor[?] => descriptor }
      .sortBy(_.eventType)

  def problems(events: List[DomainEventDescriptor[?]], samples: Map[String, String]): List[String] = {
    val eventProblems = events.flatMap { event =>
      val texts = payloads(samples.getOrElse(event.eventType, "[]")).fold(
        error => List(unreadable(error)),
        {
          case Nil      => List(s"no sample. Put a payload in $Folder/${event.eventType}$Extension")
          case payloads => payloads.flatMap(read(event, _).left.toOption.map(unreadable))
        }
      )
      texts.map(text => s"${event.eventType}: $text")
    }
    val orphans = (samples.keySet -- events.map(_.eventType)).toList.sorted.map { eventType =>
      s"$eventType: no event has this type, though rows of it may still be delivered. Restore the event, or delete the sample if it is retired"
    }
    eventProblems ++ orphans
  }

  private def payloads(sample: String): Either[Throwable, List[Json]] =
    parse(sample).map(json => json.asArray.fold(List(json))(_.toList))

  private def read(event: DomainEventDescriptor[?], payload: Json): Either[Throwable, Any] =
    Either.catchNonFatal(event.codec.decode(payload)).flatten

  private def unreadable(error: Throwable): String = s"the class can't read a stored payload: ${error.getMessage}"

  private def locationOf(loaded: Class[?]): String = loaded.getProtectionDomain.getCodeSource.getLocation.toString
}
