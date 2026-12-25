package madrileno.utils.http

import cats.effect.IO
import cats.syntax.all.*
import com.comcast.ip4s.{Cidr, IpAddress}
import madrileno.utils.observability.{LoggingSupport, TelemetryContext}
import org.http4s.{Header, Request, Status}
import org.typelevel.ci.CIString
import org.typelevel.otel4s.Attribute
import pl.iterators.stir.server.{Directive, Directive0}

import scala.concurrent.duration.FiniteDuration

trait RateLimitDirectives extends LoggingSupport { self: BaseRouter =>
  protected def rateLimiterRuntime: RateLimiterRuntime

  private def rateLimiter: RateLimiter              = rateLimiterRuntime.rateLimiter
  private def trustedProxies: List[Cidr[IpAddress]] = rateLimiterRuntime.trustedProxies

  val byClientIp: Request[IO] => String =
    req => req.remoteAddr.fold("unknown")(_.toString)

  val byClientIpForwarded: Request[IO] => String = { req =>
    def isTrusted(ip: IpAddress): Boolean = trustedProxies.exists(_.contains(ip))
    req.remoteAddr match {
      case Some(socket) if isTrusted(socket) =>
        forwardedFor(req).reverse.dropWhile(isTrusted).headOption.getOrElse(socket).toString
      case Some(socket) => socket.toString
      case None         => "unknown"
    }
  }

  private def forwardedFor(req: Request[IO]): List[IpAddress] =
    req.headers
      .get(CIString("X-Forwarded-For"))
      .toList
      .flatMap(_.toList)
      .flatMap(_.value.split(",").toList)
      .map(_.trim)
      .flatMap(IpAddress.fromString)

  def byHeader(name: String): Request[IO] => String =
    req => req.headers.get(CIString(name)).fold("unknown")(values => s"$name: ${values.head.value}")

  def rateLimited(
    name: String,
    to: Long,
    within: FiniteDuration,
    by: Request[IO] => String = byClientIpForwarded
  )(using TelemetryContext
  ): Directive0 = Directive { inner =>
    extractRequest { req =>
      val caller = by(req)
      onSuccess(rateLimiter.increment(s"$name:$caller", within).flatTap(count => rejected(name, caller, to, within, count).whenA(count > to))) {
        count =>
          if (count > to)
            respondWithHeader(Header.Raw(CIString("Retry-After"), within.toSeconds.toString)) {
              complete(error(Status.TooManyRequests, "rate-limited", s"Too many requests; retry after ${within.toSeconds}s"))
            }
          else inner(())
      }
    }
  }

  private def rejected(
    name: String,
    caller: String,
    to: Long,
    within: FiniteDuration,
    count: Long
  )(using tc: TelemetryContext
  ): IO[Unit] =
    tc.meter.counter[Long]("rate_limit.rejected").create.flatMap(_.inc(Attribute("limiter", name))) *>
      logger
        .info(s"Rate limit $name: ${tc.masking.body(None, caller)} made more than $to requests in $within, answering 429")
        .whenA(count == to + 1)
}
