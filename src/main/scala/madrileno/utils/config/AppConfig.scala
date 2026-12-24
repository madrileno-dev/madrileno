package madrileno.utils.config

import pureconfig.ConfigReader
import pureconfig.generic.derivation.EnumConfigReader

enum Environment derives EnumConfigReader {
  case Dev, Test, Staging, Prod
}

final case class AppConfig(
  name: String,
  environment: Environment,
  version: String)
    derives ConfigReader
