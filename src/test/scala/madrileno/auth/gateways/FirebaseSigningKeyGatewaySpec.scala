package madrileno.auth.gateways

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Ref}
import io.circe.Json
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.WebSocketStreamBackend
import sttp.client4.impl.cats.CatsMonadAsyncError
import sttp.client4.testing.{ResponseStub, WebSocketStreamBackendStub}
import sttp.model.{Header, StatusCode}

import scala.concurrent.duration.DurationInt

class FirebaseSigningKeyGatewaySpec extends AsyncWordSpec with AsyncIOSpec with Matchers {

  private val certificatePem: String =
    """-----BEGIN CERTIFICATE-----
      |MIIDFTCCAf2gAwIBAgIUco1KL8llG9L6FfbVXzvJMBQTtyIwDQYJKoZIhvcNAQEL
      |BQAwGTEXMBUGA1UEAwwObWFkcmlsZW5vLXRlc3QwIBcNMjYxMDEzMTQ0MTIyWhgP
      |MjEyNjA5MTkxNDQxMjJaMBkxFzAVBgNVBAMMDm1hZHJpbGVuby10ZXN0MIIBIjAN
      |BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEApnV9LFLqEeiOTqdtvHXkTU/3tNCQ
      |jUa3KY8P42QiD6Y53DLuPVhdJDUkj86FJEru3h2xoQaibocSLF5qbLjCbEVAg2Vc
      |pJeWXT32RoWU8DiILMb4f98J4hVA2eMOy7AAbDa1k0OjHL9/MTZQHTVZQOGOf8Bo
      |23DYHm4UqN8Bvg93+PvAgDHdC9rP2997E1wkiyImFImBwTxQbITv+YbiI+sIbI2Y
      |GCaAYZcdqeUJM7Ru0EQWzUna1ec5HvoPRyY3niUfbyzAaSNq2kOQKCbUBuvPrKui
      |3LbczhgwtBfrf2t9kIW4GORdVr/9HKF7osBZnVnOADFpVPxCFxgPRa01AQIDAQAB
      |o1MwUTAdBgNVHQ4EFgQUQas8BDT4/EvmHtpGjMSmk6qLDNMwHwYDVR0jBBgwFoAU
      |Qas8BDT4/EvmHtpGjMSmk6qLDNMwDwYDVR0TAQH/BAUwAwEB/zANBgkqhkiG9w0B
      |AQsFAAOCAQEAJ9Fpxz25/lQtrWL1y3PKqSKKBBsG3A5rMoU4DCEIvClKnfT7ZNiI
      |uJFhbIoha6trCq3kBZNCDtfWiozyVtUVQUnCpBemqFd3u3B6e8dx4UIbTeTzbYJw
      |9pnKHgmEHFn0IFVY46r2bZHceS2D/wrVuu+yActFzCI12/gyxyxQnluY8N2T+vb2
      |DVNuwguVire6nxYjwzp6PbBF2QOsnru6gYnEVTytXptSw+USn6Yvus5AufavPfO6
      |9k6LqCItTsUQyH0x3blisYSXFz7oq+fKJJT0rRbe+mdfKPGFSueFRhbtZFpmVaFs
      |b9qhXTnwEJy5DtqtIfV0RWuXmMv+g6Y/dg==
      |-----END CERTIFICATE-----
      |""".stripMargin

  private def certsJson(kids: String*): String =
    kids.map(kid => s""""$kid": ${Json.fromString(certificatePem).noSpaces}""").mkString("{", ",", "}")

  private def backend(
    calls: Ref[IO, Int],
    body: String,
    headers: Header*
  ): WebSocketStreamBackend[IO, Fs2Streams[IO]] =
    WebSocketStreamBackendStub[IO, Fs2Streams[IO]](new CatsMonadAsyncError[IO]()).whenAnyRequest
      .thenRespondF(_ => calls.update(_ + 1).as(ResponseStub.adjust(body, StatusCode.Ok, headers.toList)))

  "FirebaseSigningKeyGateway.keyFor" should {
    "parse the PEM certificate for the requested kid" in {
      for {
        calls <- Ref.of[IO, Int](0)
        gateway = new FirebaseSigningKeyGateway(backend(calls, certsJson("kid-a", "kid-b")))
        key <- gateway.keyFor("kid-b")
      } yield key.map(_.getAlgorithm) shouldBe Some("RSA")
    }

    "serve subsequent lookups from the cache while Cache-Control max-age is in effect" in {
      for {
        calls <- Ref.of[IO, Int](0)
        gateway = new FirebaseSigningKeyGateway(backend(calls, certsJson("kid-a"), Header("Cache-Control", "public, max-age=3600")))
        _ <- gateway.keyFor("kid-a")
        _ <- gateway.keyFor("kid-a")
        n <- calls.get
      } yield n shouldBe 1
    }

    "refetch once the cached certificates have expired" in {
      for {
        calls <- Ref.of[IO, Int](0)
        gateway = new FirebaseSigningKeyGateway(backend(calls, certsJson("kid-a"), Header("Cache-Control", "max-age=0")))
        _ <- gateway.keyFor("kid-a")
        _ <- IO.sleep(DurationInt(1100).millis)
        _ <- gateway.keyFor("kid-a")
        n <- calls.get
      } yield n shouldBe 2
    }

    "find nothing when the kid is not in the fetched set" in {
      for {
        calls <- Ref.of[IO, Int](0)
        gateway = new FirebaseSigningKeyGateway(backend(calls, certsJson("kid-a")))
        result <- gateway.keyFor("kid-zzz")
      } yield result shouldBe None
    }

    "raise when the certificate endpoint keeps failing, after two more tries" in {
      for {
        calls <- Ref.of[IO, Int](0)
        failing = WebSocketStreamBackendStub[IO, Fs2Streams[IO]](new CatsMonadAsyncError[IO]()).whenAnyRequest
                    .thenRespondF(_ => calls.update(_ + 1).as(ResponseStub.adjust("nope", StatusCode.ServiceUnavailable)))
        raised <- new FirebaseSigningKeyGateway(failing).keyFor("kid-a").attempt
        n      <- calls.get
      } yield (raised.isLeft, n) shouldBe (true, 3)
    }
  }
}
