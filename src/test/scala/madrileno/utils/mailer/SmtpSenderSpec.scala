package madrileno.utils.mailer

import cats.effect.testing.scalatest.AsyncIOSpec
import cats.effect.{IO, Resource}
import madrileno.support.TestMailpit
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AsyncWordSpec

import java.io.{PrintWriter, StringWriter}
import java.net.ServerSocket
import scala.io.Source
import scala.util.Using

class SmtpSenderSpec extends AsyncWordSpec with AsyncIOSpec with Matchers with TestMailpit {

  private lazy val sender = SmtpSender(MailerConfig(host = mailpitHost, port = mailpitSmtpPort, fromAddress = "test@example.com", tls = false))

  "SmtpSender" should {
    "send plain text email" in {
      val mail =
        SerializedMail(to = List("user@example.com"), subject = "Plain text test", body = SerializedMailBody.Text("Hello, this is plain text."))

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "Plain text test"))
      } yield {
        messages should have size 1
        messages.head.subject shouldBe "Plain text test"
      }
    }

    "send HTML email" in {
      val mail = SerializedMail(
        to = List("user@example.com"),
        subject = "HTML test",
        body = SerializedMailBody.Html("<html><body><h1>Hello</h1><p>World</p></body></html>")
      )

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "HTML test"))
        detail   <- getMessage(messages.head.id)
      } yield {
        detail.html should include("<h1>Hello</h1>")
        detail.html should include("<p>World</p>")
      }
    }

    "send multipart email with both text and HTML" in {
      val mail = SerializedMail(
        to = List("user@example.com"),
        subject = "Both test",
        body = SerializedMailBody.Both("Plain version", "<html><body><b>HTML version</b></body></html>")
      )

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "Both test"))
        detail   <- getMessage(messages.head.id)
      } yield {
        detail.html should include("<b>HTML version</b>")
        detail.text should include("Plain version")
      }
    }

    "send email with attachment" in {
      val mail = SerializedMail(
        to = List("user@example.com"),
        subject = "Attachment test",
        body = SerializedMailBody.Text("See attached."),
        attachments = List(Attachment("hello.txt", "text/plain", "Hello from file!".getBytes("UTF-8")))
      )

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "Attachment test"))
        detail   <- getMessage(messages.head.id)
      } yield {
        detail.attachmentCount shouldBe 1
      }
    }

    "send email with inline attachment" in {
      val imageData = Array.fill(100)(0x42.toByte)
      val mail      = SerializedMail(
        to = List("user@example.com"),
        subject = "Inline test",
        body = SerializedMailBody.Html("<html><body><img src='cid:test-img'/></body></html>"),
        inlineAttachments = List(InlineAttachment("test-img", "image.bin", "application/octet-stream", imageData))
      )

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "Inline test"))
        detail   <- getMessage(messages.head.id)
      } yield {
        detail.html should include("cid:test-img")
        detail.inlineCount shouldBe 1
      }
    }

    "set correct recipients" in {
      val mail = SerializedMail(
        to = List("a@example.com", "b@example.com"),
        subject = "Multi-recipient",
        body = SerializedMailBody.Text("Hello both"),
        cc = List("cc@example.com")
      )

      for {
        _        <- clearMailpit()
        _        <- sender.send(mail)
        messages <- waitForMail(_.exists(_.subject == "Multi-recipient"))
      } yield {
        messages should have size 1
      }
    }

    "say why a mail was not sent without showing its addresses" in {
      def errorOf(to: String, port: Int): IO[String] =
        SmtpSender(MailerConfig(host = "localhost", port = port, fromAddress = "test@example.com", tls = false))
          .send(SerializedMail(to = List(to), subject = "Refused", body = SerializedMailBody.Text("Hello")))
          .attempt
          .map(_.fold(error => { val text = new StringWriter; error.printStackTrace(new PrintWriter(text)); text.toString }, _ => "sent"))

      for {
        refused <- refusingServer.use(errorOf("ann@example.com", _))
        invalid <- errorOf("Ann Lee", mailpitSmtpPort)
      } yield {
        refused should (include("550 5.1.1 <REDACTED> User unknown") and include("SmtpSender") and not include "ann@example.com")
        invalid should (include("AddressException") and not include "Ann Lee")
      }
    }
  }

  private def refusingServer: Resource[IO, Int] = {
    def answer(command: String): String = command.take(4).toUpperCase match {
      case "RCPT" => s"550 5.1.1 ${command.dropWhile(_ != '<')} User unknown"
      case "QUIT" => "221 bye"
      case _      => "250 ok"
    }
    def serve(server: ServerSocket): IO[Unit] = IO.blocking {
      Using.resource(server.accept()) { connection =>
        val out = new PrintWriter(connection.getOutputStream, true)
        out.print("220 ready\r\n")
        out.flush()
        Source.fromInputStream(connection.getInputStream).getLines().foreach { command =>
          out.print(s"${answer(command)}\r\n")
          out.flush()
        }
      }
    }
    Resource
      .fromAutoCloseable(IO.blocking(new ServerSocket(0)))
      .flatMap(server => serve(server).attempt.cancelable(IO.blocking(server.close())).background.map(_ => server.getLocalPort))
  }
}
