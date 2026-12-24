package madrileno.sourcechecks

import madrileno.utils.events.outbox.DomainEventDescriptor
import madrileno.utils.events.{EventCodec, given}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pl.iterators.kebs.opaque.Opaque

import java.util.UUID

private opaque type ProbeId = UUID

private object ProbeId extends Opaque[ProbeId, UUID]

private final case class ProbeOpened(probeId: ProbeId, note: Option[String]) derives EventCodec

private object ProbeOpened {
  given DomainEventDescriptor[ProbeOpened] = DomainEventDescriptor("probe-opened.v1", "probe", _.probeId)
}

private object ProbeEvents {
  final case class Closed(probeId: ProbeId) derives EventCodec

  object Closed {
    given DomainEventDescriptor[Closed] = DomainEventDescriptor("probe-closed.v1", "probe", _.probeId)
  }
}

class EventSamplesSpec extends AnyWordSpec with Matchers {

  private val advice = List(
    "Rows in domain_event stay forever, and a delivery is dropped when the class can't read its payload. For a new event, write the JSON that",
    "its class stores. A sample that no longer decodes stands for rows in production, so don't edit it: make the new field an Option,",
    "write a tolerant decoder, or publish a new version of the event, as doc `outbox` says under \"Versioning an event\"."
  )

  "Outbox events" should {
    "each have a stored sample that their class can read" in {
      val problems = EventSamples.problems(EventSamples.declared, EventSamples.stored)
      if (problems.isEmpty) succeed
      else fail(("outbox events and their stored samples disagree:" :: problems.map(problem => s"  $problem") ::: advice).mkString("\n"))
    }
  }

  "The samples" should {
    val opened = List(summon[DomainEventDescriptor[ProbeOpened]])
    val id     = "0190a5b0-7c1e-7d3a-9f42-6b1d2c3e4f50"

    "be asked for each event that an object declares, nested ones included" in {
      EventSamples.declaredNextTo(getClass).map(_.eventType) should contain allOf ("probe-opened.v1", "probe-closed.v1")
    }

    "match when the class reads every payload in the file" in {
      EventSamples.problems(opened, Map("probe-opened.v1" -> s"""{"probeId": "$id"}""")) shouldBe Nil
      EventSamples.problems(opened, Map("probe-opened.v1" -> s"""[{"probeId": "$id"}, {"probeId": "$id", "note": "late"}]""")) shouldBe Nil
    }

    "be missing when there is no file, or no payload in it" in {
      val missing = List("probe-opened.v1: no sample. Put a payload in src/test/resources/domain-events/probe-opened.v1.json")
      EventSamples.problems(opened, Map.empty) shouldBe missing
      EventSamples.problems(opened, Map("probe-opened.v1" -> "[]")) shouldBe missing
    }

    "fail when the class can't read one of the payloads, or the file isn't JSON" in {
      EventSamples.problems(opened, Map("probe-opened.v1" -> s"""[{"probeId": "$id"}, {"probe": "$id"}]""")) shouldBe
        List("probe-opened.v1: the class can't read a stored payload: DecodingFailure at .probeId: Missing required field")
      EventSamples.problems(opened, Map("probe-opened.v1" -> "{")).map(_.takeWhile(_ != '(')) shouldBe
        List("probe-opened.v1: the class can't read a stored payload: exhausted input")
    }

    "fail when no event has their type any more" in {
      EventSamples.problems(Nil, Map("probe-opened.v1" -> "{}")) shouldBe List(
        "probe-opened.v1: no event has this type, though rows of it may still be delivered. Restore the event, or delete the sample if it is retired"
      )
    }
  }
}
