package madrileno.utils.observability

import io.circe.parser.parse
import io.circe.{Decoder, Json}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class SanitizedJsonSpec extends AnyWordSpec with Matchers {

  private def json(text: String): Json = parse(text).fold(throw _, identity)

  private def sanitized(text: String): Json = SanitizedJson(json(text))

  "SanitizedJson" should {
    "keep the shape of a mail and none of its contents" in {
      sanitized("""{
        "to": ["ann@example.com"],
        "subject": "Reset your password",
        "body": { "Html": { "html": "<a href='/reset?token=s3cret'>Reset</a>" } },
        "from": null,
        "attachments": []
      }""") shouldBe json("""{
        "to": ["<string 15>"],
        "subject": "<string 19>",
        "body": { "Html": { "html": "<string 39>" } },
        "from": null,
        "attachments": []
      }""")
    }

    "keep UUIDs, timestamps and booleans" in {
      val payload =
        """{ "imageId": "0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0", "since": "2026-12-24T10:00:00.123Z", "until": "2026-12-24T10:00:00+01:00", "force": true }"""
      sanitized(payload) shouldBe json(payload)
    }

    "replace numbers and dates without a time" in {
      sanitized("""{ "salary": 12500.50, "birthDate": "1990-05-17" }""") shouldBe json("""{ "salary": "<number>", "birthDate": "<string 10>" }""")
    }

    "replace text that only contains or resembles a kept value" in {
      sanitized("""["id 0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0", "1-1-1-1-1", "0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0\n", "true"]""") shouldBe
        json("""["<string 39>", "<string 9>", "<string 37>", "<string 4>"]""")
    }

    "replace keys that don't look like field names, keeping each entry" in {
      sanitized(
        """{ "ann@example.com": true, "bob@example.com": false, "first_name2": null, "0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0": true }"""
      ) shouldBe
        json("""{ "<key 1>": true, "<key 2>": false, "first_name2": null, "0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0": true }""")
    }

    "sanitize a payload that is a single value" in {
      sanitized("\"reset-token\"") shouldBe Json.fromString("<string 11>")
      sanitized("42") shouldBe Json.fromString("<number>")
    }

    "name the place a payload can't be read at, without keys that don't look like field names" in {
      def pathOf[A: Decoder](text: String): String = Decoder[A].decodeJson(json(text)).fold(SanitizedJson.path, value => fail(s"read $value"))

      pathOf[Int]("true") shouldBe "the top level"
      pathOf[Map[String, Int]]("""{ "retries": true }""") shouldBe ".retries"
      pathOf[Map[String, List[Int]]]("""{ "sizes": [1, 2, true] }""") shouldBe ".sizes[2]"
      pathOf[Map[String, Map[String, Int]]]("""{ "limits": { "ann@example.com": true } }""") shouldBe ".limits.<key>"
      pathOf[Map[String, List[Map[String, Int]]]]("""{ "ann@example.com": [{}, { "0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0": true }] }""") shouldBe
        ".<key>[1].0193f2c1-7a4e-7c1b-9d53-2f6a8e41b7d0"
    }
  }
}
