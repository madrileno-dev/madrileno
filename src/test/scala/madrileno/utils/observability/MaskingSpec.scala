package madrileno.utils.observability

import io.circe.parser.parse
import io.circe.{Decoder, Json}
import org.http4s.Uri
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.duration.*

class MaskingSpec extends AnyWordSpec with Matchers {

  private val masking = Masking.default
  private val dev     = new Masking(showPersonalData = true)

  private def json(text: String): Json = parse(text).fold(throw _, identity)

  private def failureOf[A: Decoder](text: String): Throwable = json(text).as[A].left.getOrElse(fail("expected a decoding failure"))

  "hides" should {
    "hide secrets and personal data by name, in any casing" in {
      List("password", "refresh_token", "x-algolia-api-key", "emailAddress", "userEmail", "full_name", "avatarUrl", "phoneNumbers", "Home-Address")
        .filterNot(masking.hides) shouldBe empty
    }

    "show everything else, unknown names included" in {
      List("name", "wineName", "ipAddress", "userAgent", "salary", "emailVerified", "email_verified", "storageKey", "flag_key", "targetingKey")
        .filter(masking.hides) shouldBe empty
    }

    "show personal data but no secrets when the setting is on" in {
      List("email", "fullName").filter(dev.hides) shouldBe empty
      List("password", "refresh_token").filterNot(dev.hides) shouldBe empty
    }
  }

  "text" should {
    "mask email addresses and keep the rest" in {
      masking.text("Key (email)=(ann@example.com) exists") shouldBe "Key (email)=(REDACTED) exists"
      masking.text("""{\"to\":\"ann@example.com\"}""") shouldBe """{\"to\":\"REDACTED\"}"""
      masking.text("nothing to hide, id 42") shouldBe "nothing to hide, id 42"
    }

    "mask an address that was cut off or percent-encoded" in {
      masking.text("cut at ann@") shouldBe "cut at REDACTED"
      masking.text("q=ann%40example.com&page=2") shouldBe "q=REDACTED&page=2"
    }

    "stay fast on a long run without an address" in {
      val started = Deadline.now
      masking.text("a" * 1000000) should have length 1000000
      (Deadline.now - started) should be < 5.seconds
    }

    "change nothing when personal data is shown" in {
      dev.text("write to ann@example.com") shouldBe "write to ann@example.com"
    }
  }

  "json" should {
    "mask fields by name at any depth and addresses in free text" in {
      masking.json(json("""{"user":{"fullName":"Ann Lee","id":"u1"},"note":"write to ann@example.com","amount":12.5,"tokens":[1,2]}""")) shouldBe
        json("""{"user":{"fullName":"REDACTED","id":"u1"},"note":"write to REDACTED","amount":12.5,"tokens":"REDACTED"}""")
    }

    "mask addresses used as keys without losing entries" in {
      masking.json(json("""{"ann@example.com":true,"bob@example.com":false}""")) shouldBe json("""{"REDACTED":true,"REDACTED 2":false}""")
    }

    "mask the extra fields it is given" in {
      masking.json(json("""{"subject":"Hi","id":1}"""), alsoHide = Set("subject")) shouldBe json("""{"subject":"REDACTED","id":1}""")
    }

    "show personal data but no secrets when the setting is on" in {
      dev.json(json("""{"email":"ann@example.com","password":"x","subject":"Hi"}"""), alsoHide = Set("subject")) shouldBe
        json("""{"email":"ann@example.com","password":"REDACTED","subject":"Hi"}""")
    }
  }

  "body" should {
    "mask JSON, whatever content type it comes with" in {
      masking.body(Some("application/json; charset=utf-8"), """{"email":"a@b.c","amount":5}""") shouldBe """{"email":"REDACTED","amount":5}"""
      masking.body(Some("application/problem+json"), """{"token":"s3cret"}""") shouldBe """{"token":"REDACTED"}"""
      masking.body(Some("text/plain"), """{"token":"s3cret"}""") shouldBe """{"token":"REDACTED"}"""
      masking.body(None, """{"token":"s3cret"}""") shouldBe """{"token":"REDACTED"}"""
    }

    "say how long broken JSON is instead of showing it" in {
      masking.body(Some("application/json"), """{"token":"s3cret""") shouldBe "<invalid JSON, 16 chars>"
    }

    "mask form fields" in {
      masking.body(Some("application/x-www-form-urlencoded"), "email=a@b.c&page=2") shouldBe "email=REDACTED&page=2"
    }

    "show other text, without addresses" in {
      masking.body(Some("text/html"), "<h1>502</h1> ops@example.com") shouldBe "<h1>502</h1> REDACTED"
    }

    "survive JSON nested as deep as the parser accepts, and deeper" in {
      def nested(depth: Int): String = "[" * depth + "]" * depth
      masking.body(Some("application/json"), nested(1000)) shouldBe nested(1000)
      masking.body(Some("application/json"), nested(100000)) shouldBe "<invalid JSON, 200000 chars>"
    }

    "leave an empty body empty" in {
      masking.body(Some("application/json"), "") shouldBe ""
    }
  }

  "uri" should {
    "mask parameters by name, credentials, and addresses anywhere" in {
      def masked(uri: String): String = masking.uri(Uri.unsafeFromString(uri)).renderString

      masked("https://p.example/x?token=s3cret&page=2") shouldBe "https://p.example/x?token=REDACTED&page=2"
      masked("https://user:pw@p.example/x") shouldBe "https://REDACTED:REDACTED@p.example/x"
      masked("https://p.example/users/ann%40example.com/orders?q=ann%40example.com&page=2") shouldBe
        "https://p.example/users/REDACTED/orders?q=REDACTED&page=2"
      masked("https://p.example/wines/42?sort=price&flag") shouldBe "https://p.example/wines/42?sort=price&flag"
    }
  }

  "url" should {
    "drop the query of a URL it can't parse" in {
      masking.url("https://p.example/x?token=s3cret&page=2") shouldBe "https://p.example/x?token=REDACTED&page=2"
      masking.url("https://p.example/a b?token=s3cret") shouldBe "https://p.example/a b"
    }
  }

  "failure" should {
    "say where and what was wrong" in {
      val message = masking.failure(failureOf[Map[String, String]]("""{"count":7}"""))
      message shouldBe "at .count: Got value '7' with wrong type, expecting string"
    }

    "keep the value of a masked field out" in {
      val message = masking.failure(failureOf[Map[String, String]]("""{"email":["Ann Lee"]}"""))
      message should (include("at .email") and not include "Ann Lee")
    }

    "keep the value of an extra field out" in {
      val message = masking.failure(failureOf[Map[String, String]]("""{"body":["reset-token"]}"""), alsoHide = Set("body"))
      message should (include("at .body") and not include "reset-token")
    }

    "mask fields inside the value it quotes" in {
      val message = masking.failure(failureOf[Map[String, String]]("""{"user":{"password":"s3cret","id":"u1"}}"""))
      message should (include("at .user") and include("u1") and not include "s3cret")
    }

    "mask an address in the path and keep the rest of the path" in {
      masking.failure(failureOf[Map[String, Map[String, Int]]]("""{"watchers":{"ann@example.com":"x"}}""")) shouldBe "at .watchers.REDACTED: Int"
    }

    "not quote broken JSON" in {
      masking.failure(parse("s3cret").left.getOrElse(fail("expected a parsing failure"))) shouldBe "invalid JSON"
    }

    "mask addresses in any other error" in {
      masking.failure(new IllegalArgumentException("no user ann@example.com")) shouldBe "java.lang.IllegalArgumentException: no user REDACTED"
    }
  }
}
