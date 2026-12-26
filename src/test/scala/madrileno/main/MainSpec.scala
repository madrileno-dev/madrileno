package madrileno.main

import madrileno.utils.config.Environment
import madrileno.utils.observability.Masking
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pureconfig.ConfigSource

import scala.concurrent.duration.*

class MainSpec extends AnyWordSpec with Matchers {

  "Main.shutdownHookTimeout" should {
    "stop waiting just inside the drain window plus 15 seconds" in {
      Main.shutdownHookTimeout(ConfigSource.string("http.shutdown-timeout = 30s")) shouldBe 44.seconds
    }

    "follow a longer drain window" in {
      Main.shutdownHookTimeout(ConfigSource.string("http.shutdown-timeout = 2m")) shouldBe 134.seconds
    }

    "not cut the process short when the drain window doesn't parse, so the startup error gets logged" in {
      Main.shutdownHookTimeout(ConfigSource.string("http.shutdown-timeout = soon")) shouldBe Duration.Inf
    }

    "not cut the process short when the drain window is missing" in {
      Main.shutdownHookTimeout(ConfigSource.string("http {}")) shouldBe Duration.Inf
    }
  }

  "Main.personalDataWarning" should {
    "speak up when personal data is shown outside dev, and only then" in {
      val shown  = Masking.Config(showPersonalData = true, showContents = true)
      val masked = Masking.Config(showPersonalData = false, showContents = true)
      Main.personalDataWarning(Environment.Prod, shown).getOrElse("") should include("LOG_SHOW_PERSONAL_DATA")
      Main.personalDataWarning(Environment.Prod, masked) shouldBe None
      Main.personalDataWarning(Environment.Dev, shown) shouldBe None
    }
  }
}
