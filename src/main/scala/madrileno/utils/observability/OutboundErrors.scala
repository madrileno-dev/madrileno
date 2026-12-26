package madrileno.utils.observability

import sttp.client4.ResponseException.{DeserializationException, UnexpectedStatusCode}
import sttp.client4.SttpClientException.*
import sttp.client4.{Response, ResponseException, SttpClientException, basicRequest}
import sttp.model.{HeaderNames, Uri}

private[observability] object OutboundErrors {
  def masked(error: Throwable, masking: Masking): Throwable = error match {
    case failure: SttpClientException =>
      val url     = masking.url(failure.request.uri.toString)
      val request =
        if (url == failure.request.uri.toString) failure.request else basicRequest.method(failure.request.method, Uri.unsafeParse(url))
      val shown = failure match {
        case e: ResponseHandlingException[?] => new ResponseHandlingException(request, maskedAnswer(e.responseException, masking))
        case e: TooManyRedirectsException    => new TooManyRedirectsException(request, e.redirects)
        case e: TimeoutException             => new TimeoutException(request, e.cause)
        case e: ReadException                => new ReadException(request, e.cause)
        case e: ConnectException             => new ConnectException(request, e.cause)
      }
      shown.setStackTrace(failure.getStackTrace)
      shown
    case failure: ResponseException[?] => maskedAnswer(failure, masking)
    case other                         => other
  }

  def masked[T](response: Response[T], masking: Masking): Response[T] = response.body match {
    case Left(failure: ResponseException[?]) =>
      response.copy(body = Left(maskedAnswer(failure, masking)).asInstanceOf[T]) // scalafix:ok DisableSyntax.asInstanceOf
    case _ => response
  }

  private def maskedAnswer[E](failure: ResponseException[E], masking: Masking): ResponseException[E] = {
    val shown = failure match {
      case e: UnexpectedStatusCode[E]  => new MaskedUnexpectedStatusCode(e, masking)
      case e: DeserializationException => new MaskedDeserializationException(e, masking)
    }
    shown.setStackTrace(failure.getStackTrace)
    shown
  }

  private final class MaskedUnexpectedStatusCode[E](failure: UnexpectedStatusCode[E], masking: Masking)
      extends UnexpectedStatusCode[E](failure.body, failure.response) {
    override def getMessage: String = {
      val answer = failure.body match {
        case text: String => masking.body(failure.response.header(HeaderNames.ContentType), text)
        case decoded      => s"<${decoded.getClass.getSimpleName}>"
      }
      s"statusCode: ${failure.response.code}, response: $answer"
    }
  }

  private final class MaskedDeserializationException(failure: DeserializationException, masking: Masking)
      extends DeserializationException(failure.body, failure.cause, failure.response) {
    override def getMessage: String  = masking.failure(failure.cause)
    override def getCause: Throwable = Option.empty[Throwable].orNull
  }
}
