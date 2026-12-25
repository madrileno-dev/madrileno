package madrileno.utils.observability

import sttp.client4.SttpClientException.*
import sttp.client4.{SttpClientException, basicRequest}
import sttp.model.Uri

private[observability] object OutboundErrors {
  def masked(error: Throwable, masking: Masking): Throwable = error match {
    case failure: SttpClientException =>
      val url = masking.url(failure.request.uri.toString)
      if (url == failure.request.uri.toString) failure
      else {
        val request = basicRequest.method(failure.request.method, Uri.unsafeParse(url))
        val shown   = failure match {
          case e: ResponseHandlingException[?] => new ResponseHandlingException(request, e.responseException)
          case e: TooManyRedirectsException    => new TooManyRedirectsException(request, e.redirects)
          case e: TimeoutException             => new TimeoutException(request, e.cause)
          case e: ReadException                => new ReadException(request, e.cause)
          case e: ConnectException             => new ConnectException(request, e.cause)
        }
        shown.setStackTrace(failure.getStackTrace)
        shown
      }
    case other => other
  }
}
