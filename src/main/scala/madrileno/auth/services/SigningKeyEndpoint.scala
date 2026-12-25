package madrileno.auth.services

import cats.effect.IO
import io.circe.Decoder
import retry.RetryPolicies.*
import retry.{HandlerDecision, RetryPolicy, retryingOnErrors}
import sttp.capabilities.fs2.Fs2Streams
import sttp.client4.circe.*
import sttp.client4.{ResponseException, SttpClientException, WebSocketStreamBackend, basicRequest}
import sttp.model.{Header, Uri}

import java.io.IOException
import java.util.concurrent.TimeoutException
import scala.concurrent.duration.*

private[services] object SigningKeyEndpoint {
  private val attemptTimeout                    = 3.seconds
  private val retryPolicy: RetryPolicy[IO, Any] = limitRetries[IO](2).join(exponentialBackoff[IO](200.millis))

  def get[A: Decoder](uri: Uri, http: WebSocketStreamBackend[IO, Fs2Streams[IO]]): IO[(A, Seq[Header])] = {
    val attempt = basicRequest
      .get(uri)
      .response(asJson[A])
      .send(http)
      .timeout(attemptTimeout)
      .flatMap(response => IO.fromEither(response.body).map((_, response.headers)))
    retryingOnErrors(attempt)(
      policy = retryPolicy,
      errorHandler = (error, _) => IO.pure(if (isTransient(error)) HandlerDecision.Continue else HandlerDecision.Stop)
    )
  }

  private def isTransient(error: Throwable): Boolean = error match {
    case ResponseException.UnexpectedStatusCode(_, response) => response.code.isServerError
    case _: SttpClientException.ResponseHandlingException[?] => false
    case _: SttpClientException                              => true
    case _: TimeoutException                                 => true
    case _: IOException                                      => true
    case _                                                   => false
  }
}
