package madrileno.utils.observability

import io.circe.parser.parse
import io.circe.{Decoder, Json}
import org.http4s.Uri
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import skunk.RedactionStrategy

import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.*
import scala.util.Try

class MaskingSpec extends AnyWordSpec with Matchers {

  private val masking = Masking.default
  private val dev     = new Masking(showPersonalData = true)

  private def json(text: String): Json = parse(text).fold(throw _, identity)

  private def slowOnLongText(mask: String => String)(texts: (String, String, Int)*): Seq[(String, String, Int)] = {
    val threads                               = ManagementFactory.getThreadMXBean
    def cpuTime(text: String): FiniteDuration = {
      val started = threads.getCurrentThreadCpuTime
      val _       = mask(text)
      (threads.getCurrentThreadCpuTime - started).nanos
    }
    texts.filter { case (start, part, times) =>
      val short = cpuTime(start + part * (times / 4))
      cpuTime(start + part * times) > short * 10 + 500.millis
    }
  }

  private def failureOf[A: Decoder](text: String): Throwable = json(text).as[A].left.getOrElse(fail("expected a decoding failure"))

  "hides" should {
    "hide secrets and personal data by name, in any casing" in {
      List("password", "refresh_token", "x-algolia-api-key", "emailAddress", "userEmail", "full_name", "avatarUrl", "phoneNumbers", "Home-Address")
        .filterNot(masking.hides) shouldBe empty
    }

    "hide secrets that do not sound like one, whatever the settings" in {
      val names = List(
        "pin",
        "pinCode",
        "pincode",
        "recovery_code",
        "backupCodes",
        "creditCardNumber",
        "connectionString",
        "db-connection-string",
        "passcode",
        "totp",
        "totp_code"
      )
      names.filterNot(masking.hides) shouldBe empty
      names.filterNot(dev.hides) shouldBe empty
      List("pinned", "shippingCode", "cardType", "connectionCount").filter(masking.hides) shouldBe empty
    }

    "hide a birth date and the addresses of an order, but not their ids" in {
      List("dob", "shippingAddress", "billing_address", "delivery-address", "shippingAddresses", "home_addresses").filterNot(
        masking.hides
      ) shouldBe empty
      List("shippingAddressId", "billing_address_id", "deliveryAddressId", "shippingMethod", "billingPeriod").filter(masking.hides) shouldBe empty
    }

    "show everything else, unknown names included" in {
      List("name", "wineName", "ipAddress", "userAgent", "salary", "emailVerified", "email_verified", "storageKey", "flag_key", "targetingKey")
        .filter(masking.hides) shouldBe empty
    }

    "show names that only sound secret or personal" in {
      List(
        "keys",
        "token_endpoint",
        "authorization_endpoint",
        "token_type",
        "max_tokens",
        "idempotencyKey",
        "publicKey",
        "promptTokens",
        "completion_tokens",
        "tokenCount",
        "cache_read_input_tokens",
        "cache_creation_input_tokens",
        "cached_tokens",
        "reasoning_tokens",
        "max_completion_tokens",
        "max_output_tokens",
        "prompt_tokens_details",
        "completion_tokens_details",
        "X-Idempotency-Key",
        "authProvider",
        "phoneVerified"
      )
        .filter(masking.hides) shouldBe empty
      List("key", "token", "mobile", "session").filterNot(masking.hides) shouldBe empty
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

    "mask what a link, an assignment or JSON inside it names" in {
      masking.text("see https://app.example/reset?token=abc123&page=2#access_token=xyz") shouldBe
        "see https://app.example/reset?token=REDACTED&page=2#access_token=REDACTED"
      masking.text("login failed for password=hunter2 at 10:00") shouldBe "login failed for password=REDACTED at 10:00"
      masking.text("refused Authorization=Bearer abc.def from 10.0.0.1") shouldBe "refused Authorization=REDACTED from 10.0.0.1"
      masking.text("""body="{\"Message\":\"{\\\"token\\\":\\\"s3cret\\\",\\\"id\\\":7}\"}"""") shouldBe
        """body="{\"Message\":\"{\\\"token\\\":\\\"REDACTED\\\",\\\"id\\\":7}\"}""""
      masking.text("""{\\\"token\\\":\\\"s3\\\\\\\"cret\\\",\\\"id\\\":7}""") shouldBe """{\\\"token\\\":\\\"REDACTED\\\",\\\"id\\\":7}"""
      masking.text("""{\"private_key\":\"-----BEGIN\\nMIIEv\\n\",\"id\":7}""") shouldBe """{\"private_key\":\"REDACTED\",\"id\":7}"""
      dev.text("token=abc123 email=ann@example.com") shouldBe "token=REDACTED email=ann@example.com"
    }

    "keep a message that only talks about something secret" in {
      List("invalid token: expired", "KeyError: 'order_id'", "the session is over, sign in again", "POST /orders?page=2 -> 200 OK")
        .foreach(message => masking.text(message) shouldBe message)
    }

    "mask an address that was cut off or percent-encoded" in {
      masking.text("cut at ann@") shouldBe "cut at REDACTED"
      masking.text("q=ann%40example.com&page=2") shouldBe "q=REDACTED&page=2"
    }

    "keep the class name of an object that has no text of its own" in {
      List("handler com.example.Route$$Lambda/0x00007e8588b28800@684aca62, next", "got com.example.Order@1b2c3d4.").foreach(line =>
        masking.text(line) shouldBe line
      )
      masking.text("ann@684aca62.example, ann@684aca62.рф and ann@facade") shouldBe "REDACTED, REDACTED and REDACTED"
    }

    "mask the password in a link whose host looks like the id of an object" in {
      masking.text("Connection to postgres://app:s3cret@db123456/app refused") shouldBe "Connection to postgres://app:REDACTED/app refused"
      masking.text("amqp://guest:s3cret@abc12345:5672 and redis://:s3cret@cafe0001") shouldBe "amqp://guest:REDACTED:5672 and redis://:REDACTED"
    }

    "say that a value it would hide is empty" in {
      List("token=null for order 7", "token=None", """{\"email\":null,\"password\":\"\",\"tokens\":[],\"avatar\":{},\"id\":7}""").foreach(line =>
        masking.text(line) shouldBe line
      )
      masking.text("""token=nullable token=None(s3cret) "tokens":[null] "avatar":{"a":1}""") shouldBe
        """token=REDACTED token=REDACTED "tokens":REDACTED "avatar":REDACTED"""
      masking.body(
        Some("text/plain"),
        "User(fullName = None, email = null, phone = 601)"
      ) shouldBe "User(fullName = None, email = null, phone = REDACTED)"
    }

    "take time in proportion to the length of a run without an address" in {
      slowOnLongText(masking.text)(
        ("", "a", 100000),
        ("token=(", "token=(\\'", 40000),
        ("token=(", "\\'\\\"", 40000),
        ("token=(", "a=", 40000),
        ("token=(", "token=", 40000),
        ("token=(", "\"token\":", 40000),
        ("token=(", "\\\"token\\\":\\\"\\\\n", 40000),
        ("token=(", "--", 40000),
        ("token=(", "a ", 40000),
        ("", "a@684aca6", 40000),
        ("", "a@684aca62 ", 40000),
        ("", ":a@684aca6", 40000),
        ("", "token=null ", 40000)
      ) shouldBe empty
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

    "mask what a string value names" in {
      masking.json(json("""{"next":"https://a.example/feed?access_token=EAAB&after=x","message":"{\"password\":\"hunter2\",\"id\":7}"}""")) shouldBe
        json("""{"next":"https://a.example/feed?access_token=REDACTED&after=x","message":"{\"password\":\"REDACTED\",\"id\":7}"}""")
    }

    "mask addresses used as keys without losing entries" in {
      masking.json(json("""{"ann@example.com":true,"bob@example.com":false}""")) shouldBe json("""{"REDACTED":true,"REDACTED 2":false}""")
    }

    "say that a field it would hide is empty" in {
      val nothing = """{"email":null,"password":"","tokens":[],"avatar":{},"subject":null}"""
      masking.json(json(nothing), alsoHide = Set("subject")) shouldBe json(nothing)
      masking.json(json("""{"tokens":[null],"password":" "}""")) shouldBe json("""{"tokens":"REDACTED","password":"REDACTED"}""")
    }

    "mask the extra fields it is given" in {
      masking.json(json("""{"subject":"Hi","id":1}"""), alsoHide = Set("subject")) shouldBe json("""{"subject":"REDACTED","id":1}""")
    }

    "show personal data but no secrets when the setting is on" in {
      dev.json(json("""{"email":"ann@example.com","password":"x","subject":"Hi"}"""), alsoHide = Set("subject")) shouldBe
        json("""{"email":"ann@example.com","password":"REDACTED","subject":"REDACTED"}""")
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

    "show an answer that was only declared as JSON" in {
      masking.body(Some("application/json"), "upstream connect error, token=abc") shouldBe "upstream connect error, token=REDACTED"
      masking.body(Some("application/problem+json"), "<h1>502 Bad Gateway</h1>") shouldBe "<h1>502 Bad Gateway</h1>"
    }

    "mask form fields" in {
      masking.body(Some("application/x-www-form-urlencoded"), "email=a@b.c&page=2") shouldBe "email=REDACTED&page=2"
    }

    "show other text, without addresses" in {
      masking.body(Some("text/html"), "<h1>502</h1> ops@example.com") shouldBe "<h1>502</h1> REDACTED"
    }

    "mask values by name in text that is not JSON" in {
      masking.body(Some("application/xml"), "<r><Password>hunter2</Password><FirstName>Ann</FirstName><id>7</id></r>") shouldBe
        "<r><Password>REDACTED</Password><FirstName>REDACTED</FirstName><id>7</id></r>"
      masking.body(Some("application/xml"), """<s:FullName kind="a"><First>Ann</First></s:FullName><user password="x" id="7"/>""") shouldBe
        """<s:FullName kind="a">REDACTED</s:FullName><user password="REDACTED" id="7"/>"""
      masking.body(Some("text/plain"), "status=failed token=s3cret, fullName: Ann Lee; id: 7") shouldBe
        "status=failed token=REDACTED, fullName: REDACTED; id: 7"
      masking.body(Some("text/html"), """<script>{"token": "s3\"cret", "page": 2}</script>""") shouldBe
        """<script>{"token": "REDACTED", "page": 2}</script>"""
    }

    "mask a whole object, array or argument list that follows a name" in {
      masking.body(Some("text/html"), """<script>{"token":{"value":"s3}cret","tail":"s3cret"},"page":2}</script>""") shouldBe
        """<script>{"token":REDACTED,"page":2}</script>"""
      masking.body(Some("text/html"), """<script>var state = {tokens: ["s3cret", ["s3cret"]], page: 2}</script>""") shouldBe
        """<script>var state = {tokens: REDACTED, page: 2}</script>"""
      masking.body(Some("text/plain"), """payload "{\"token\":{\"value\":\"s3}cret\"},\"page\":2}" refused""") shouldBe
        """payload "{\"token\":REDACTED,\"page\":2}" refused"""
      masking.body(Some("text/plain"), "Login(token=Token(s3cret, Some(s3cret)), page=2)") shouldBe "Login(token=REDACTED, page=2)"
    }

    "mask a value that spans lines, next to a line of JSON as well" in {
      masking.body(Some("text/html"), "<p>\n{\"id\":1}\n<PrivateKey>\nMIIEv\nQIBAD\n</PrivateKey>\n{\"token\":\"s3cret\"}\n<id>7</id>") shouldBe
        "<p>\n{\"id\":1}\n<PrivateKey>REDACTED</PrivateKey>\n{\"token\":\"REDACTED\"}\n<id>7</id>"
    }

    "mask options and the dumps of other languages" in {
      masking.body(Some("text/plain"), "mysqldump --port=3306 --password=hunter2") shouldBe "mysqldump --port=3306 --password=REDACTED"
      masking.body(Some("text/plain"), "array(2) {\n  [\"password\"]=>\n  string(7) \"hunter2\"\n  [\"id\"]=>\n  int(7)") shouldBe
        "array(2) {\n  [\"password\"]=>\n  string(7) \"REDACTED\"\n  [\"id\"]=>\n  int(7)"
      masking.body(Some("text/plain"), "password            = hunter2\ntoken:            \"s3cret\"\nid = 7") shouldBe
        "password            = REDACTED\ntoken:            \"REDACTED\"\nid = 7"
      masking.body(Some("text/plain"), """dump {"password"=>"hunter2", "id"=>7}""") shouldBe """dump {"password"=>"REDACTED", "id"=>7}"""
      masking.body(Some("text/plain"), "Array\n(\n    [password] => hunter2\n    [id] => 7\n)") shouldBe
        "Array\n(\n    [password] => REDACTED\n    [id] => 7\n)"
    }

    "show errors and stack traces whose class names sound secret" in {
      val trace = "java.security.InvalidKeyException: Illegal key size\n\tat com.shop.TokenFilter.check(TokenFilter.java:55)\nKeyError: 'order_id'"
      masking.body(Some("text/plain"), trace) shouldBe trace
    }

    "mask what is left of a value that was cut off" in {
      masking.body(Some("application/xml"), "<r><id>7</id><Password>hunt") shouldBe "<r><id>7</id><Password>REDACTED"
      masking.body(Some("text/plain"), """[warn] "token": "s3cr""") shouldBe """[warn] "token": "REDACTED"""
      masking.body(Some("text/plain"), """[warn] "token": {"value": "s3cret", "tail": ["s3""") shouldBe """[warn] "token": REDACTED"""
    }

    "mask streams of JSON line by line" in {
      masking.body(Some("application/x-ndjson"), "{\"token\":\"s3cret\"}\n{\"id\":1}\n") shouldBe "{\"token\":\"REDACTED\"}\n{\"id\":1}"
      masking.body(Some("text/event-stream"), "event: user\ndata: {\"token\":\"s3cret\",\"id\":1}\n\n") shouldBe
        "event: user\ndata: {\"token\":\"REDACTED\",\"id\":1}\n"
    }

    "not show broken JSON that comes without its content type" in {
      masking.body(Some("text/plain"), """{"user":{"password":{"value":"s3cret"}""") shouldBe "<invalid JSON, 38 chars>"
      masking.body(None, """[{"token":"s3cret"""") shouldBe "<invalid JSON, 18 chars>"
    }

    "take time in proportion to the length of the text" in {
      slowOnLongText(masking.body(Some("text/plain"), _))(
        ("", "a", 100000),
        ("", "a=", 100000),
        ("", "<a>", 60000),
        ("", "\"", 200000),
        ("token=\"", "\\\"", 100000),
        ("", "<Password>", 20000),
        ("", "token={", 40000),
        ("", "token=()", 40000),
        ("token={\"", "\\\"", 100000),
        ("token=(", "\\'", 40000),
        ("token=(", "it\\'s ", 20000),
        ("token=('", "\\'\\\"", 20000),
        ("", "token=null ", 20000),
        ("", "email: None ", 20000)
      ) shouldBe empty
    }

    "cut JSON that is nested too deep to walk, on a small stack too" in {
      def nested(open: String, close: String): String => Int => String = value => depth => open * depth + value + close * depth
      val objects                                                      = nested("{\"a\":", "}")("1")
      val arrays                                                       = nested("[", "]")("")
      val smallText                                                    = objects(100)
      val shown                                                        = new AtomicReference[List[Try[String]]](Nil)
      val thread                                                       = Thread
        .ofPlatform()
        .stackSize(512L * 1024)
        .start(() =>
          shown.set(List(smallText, objects(4000), arrays(4000), arrays(100000)).map(text => Try(masking.body(Some("application/json"), text))))
        )
      thread.join()
      val results = shown.get.map(_.toEither.left.map(_.getClass.getSimpleName))
      results.headOption shouldBe Some(Right(smallText))
      results.slice(1, 3).map(_.map(_.contains("<nested deeper than "))) shouldBe List(Right(true), Right(true))
      results.lastOption shouldBe Some(Right("<invalid JSON, 200000 chars>"))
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
      message shouldBe "at .email: wrong type, expecting string"
    }

    "say that a masked field is missing or empty" in {
      masking.failure(
        json("{}").hcursor.get[String]("password").left.getOrElse(fail("expected a failure"))
      ) shouldBe "at .password: Missing required field"
      masking.failure(failureOf[Map[String, String]]("""{"email":null}""")) shouldBe
        "at .email: Got value 'null' with wrong type, expecting string"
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

  "a deployment that hides contents" should {
    val strict = new Masking(showPersonalData = false, showContents = false)

    "hide a body and a payload whole, and say that a body is empty" in {
      strict.body(Some("application/json"), """{"diagnosis":"flu"}""") shouldBe "<hidden, 19 chars>"
      strict.body(Some("text/plain"), "flu") shouldBe "<hidden, 3 chars>"
      strict.body(None, "") shouldBe ""
      strict.payload(json("""{"diagnosis":"flu"}""")) shouldBe "<hidden>"
      masking.payload(json("""{"diagnosis":"flu","email":"a@b.c"}""")) shouldBe """{"diagnosis":"flu","email":"REDACTED"}"""
    }

    "say where a body can't be read without quoting it" in {
      val refused: Decoder[Int] = Decoder[Int].emap(value => Left(s"$value is too much"))
      strict.failure(failureOf[Map[String, String]]("""{"count":7}""")) shouldBe "at .count: wrong type, expecting string"
      strict.failure(failureOf[Map[String, Int]]("""{"count":7}""")(using Decoder.decodeMap(using summon, refused))) shouldBe
        "at .count: the value is masked"
    }

    "still tell the client what is wrong with a value it sent" in {
      json("""{"count":7}""").as[Map[String, String]].left.map(strict.reason(_)) shouldBe Left("Got value '7' with wrong type, expecting string")
    }

    "hide every SQL value" in {
      strict.sqlValues shouldBe RedactionStrategy.All
      masking.sqlValues shouldBe RedactionStrategy.OptIn
    }

    "still show URLs and texts, masked" in {
      strict.url("https://p.example/x?token=s3cret&page=2") shouldBe "https://p.example/x?token=REDACTED&page=2"
      strict.text("no user ann@example.com, id 42") shouldBe "no user REDACTED, id 42"
    }
  }
}
