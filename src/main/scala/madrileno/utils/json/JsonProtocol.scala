package madrileno.utils.json

import cats.effect.Concurrent
import org.http4s.circe.{CirceEntityDecoder, CirceEntityEncoder, CirceInstances}
import org.http4s.{EntityDecoder, InvalidMessageBodyFailure}
import pl.iterators.kebs.circe.enums.KebsCirceEnums
import pl.iterators.kebs.enums.KebsEnum
import pl.iterators.kebs.instances.{NetInstances, TimeInstances, UtilInstances}

trait JsonProtocol
    extends CirceEntityDecoder
    with CirceEntityEncoder
    with KebsEnum
    with KebsCirceEnums
    with TimeInstances
    with UtilInstances
    with NetInstances {
  export pl.iterators.kebs.circe.flatDecoder
  export pl.iterators.kebs.circe.flatEncoder
  export pl.iterators.kebs.circe.instanceConverterEncoder
  export pl.iterators.kebs.circe.instanceConverterDecoder

  override implicit def circeEntityDecoder[F[_]: Concurrent, A: Decoder]: EntityDecoder[F, A] = JsonProtocol.failingWithoutBody.jsonOf[F, A]

  type Encoder[A] = io.circe.Encoder[A]
  val Encoder: io.circe.Encoder.type = io.circe.Encoder

  type Decoder[A] = io.circe.Decoder[A]
  val Decoder: io.circe.Decoder.type = io.circe.Decoder

  type Codec[A] = io.circe.Codec[A]
  val Codec: io.circe.Codec.type = io.circe.Codec
}

object JsonProtocol extends JsonProtocol {
  private val failingWithoutBody: CirceInstances =
    CirceInstances.builder
      .withJsonDecodeError((_, failures) =>
        InvalidMessageBodyFailure(s"Could not decode JSON at ${failures.head.pathToRootString.getOrElse("the top level")}", Some(failures.head))
      )
      .build
}
