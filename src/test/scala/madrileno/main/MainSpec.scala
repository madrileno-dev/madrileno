package madrileno.main

import cats.effect.unsafe.implicits.global
import ch.qos.logback.classic.Level
import madrileno.support.LogCapture
import madrileno.utils.config.Environment
import madrileno.utils.observability.Masking
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import pureconfig.ConfigSource

import java.net.ConnectException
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

  "Main.reportFailure" should {
    "send an error nobody handled to the log, with its stack trace" in {
      val (_, logged) = LogCapture.during(Main.reportFailure(new IllegalStateException("lost in a fiber"))).unsafeRunSync()
      logged.filter(_.getLevel == Level.ERROR).flatMap(event => Option(event.getThrowableProxy).map(_.getMessage)) should contain("lost in a fiber")
    }

    "log a lost database connection as WARN, since the pool opens another one" in {
      val (_, logged) = LogCapture.during(Main.reportFailure(new ConnectException("lost connection of a fiber"))).unsafeRunSync()
      logged.filter(event => Option(event.getThrowableProxy).exists(_.getMessage == "lost connection of a fiber")).map(_.getLevel) shouldBe List(
        Level.WARN
      )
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
