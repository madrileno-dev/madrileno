package madrileno.main

import cats.effect.std.{SecureRandom, Supervisor}
import cats.effect.unsafe.IORuntimeConfig
import cats.effect.{Clock, IO, IOApp, Resource}
import cats.syntax.all.*
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender
import madrileno.utils.cache.CacheRuntime
import madrileno.utils.config.{AppConfig, Environment}
import madrileno.utils.db.Migrations
import madrileno.utils.db.transactor.{DatabaseUnavailable, PgConfig, PgTransactor}
import madrileno.utils.events.bus.EventBusRuntime
import madrileno.utils.http.{Cors, CorsConfig, RateLimiterRuntime}
import madrileno.utils.lifecycle.releasedWithin
import madrileno.utils.observability.{LogFields, LoggingSupport, Masking, TelemetryContext}
import madrileno.utils.resilience.CircuitBreakerRuntime
import madrileno.utils.storage.{ObjectStoreRuntime, StorageConfig}
import madrileno.utils.task.{Scheduler, SchedulerConfig}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.otel4s.middleware.metrics.OtelMetrics
import org.http4s.otel4s.middleware.server.RouteClassifier
import org.http4s.otel4s.middleware.trace.SpanDataProvider
import org.http4s.otel4s.middleware.trace.redact.{HeaderRedactor, PathRedactor, QueryRedactor}
import org.http4s.otel4s.middleware.trace.server.{ServerMiddleware, ServerSpanDataProvider}
import org.http4s.server.middleware.{EntityLimiter, Metrics}
import org.http4s.{Query, RequestPrelude, Uri}
import org.typelevel.ci.CIStringSyntax
import org.typelevel.otel4s.metrics.{Meter, MeterProvider}
import org.typelevel.otel4s.oteljava.OtelJava
import org.typelevel.otel4s.trace.{Tracer, TracerProvider}
import pl.iterators.stir.server.ToHttpRoutes
import pureconfig.*
import sttp.client4.httpclient.fs2.HttpClientFs2Backend

import scala.concurrent.duration.*

object Main extends IOApp.Simple with LoggingSupport {
  private val releaseTimeout = 10.seconds
  private val exitAfterDrain = 15.seconds
  private val haltHeadroom   = 1.second

  override protected lazy val runtimeConfig: IORuntimeConfig =
    super.runtimeConfig.copy(shutdownHookTimeout = shutdownHookTimeout(ConfigSource.default))

  override protected[main] def reportFailure(error: Throwable): IO[Unit] = error match {
    case DatabaseUnavailable() => loggerWithoutTracing.warn(error)("A background fiber lost its database connection")
    case _                     => loggerWithoutTracing.error(error)("Unhandled error outside a request or a task")
  }

  private[main] def shutdownHookTimeout(config: ConfigSource): Duration =
    config.at("http.shutdown-timeout").load[FiniteDuration].fold(_ => Duration.Inf, _ + exitAfterDrain - haltHeadroom)

  private[main] def personalDataWarning(environment: Environment, masking: Masking.Config): Option[String] =
    Option.when(masking.showPersonalData && environment != Environment.Dev)(
      s"Logs and traces show names, emails and other personal data with app.environment=$environment; unset LOG_SHOW_PERSONAL_DATA to mask them"
    )

  private[main] def spanData(masking: Masking): SpanDataProvider = {
    val redactor = new QueryRedactor with PathRedactor {
      override def redactQuery(query: Query): Query     = masking.uri(Uri(query = query)).query
      override def redactPath(path: Uri.Path): Uri.Path = masking.uri(Uri(path = path)).path
    }
    val routeClassifier = new RouteClassifier {
      override def classify(request: RequestPrelude): Option[String] = {
        val classified = redactor.redactPath(request.uri.path).segments.foldLeft("") { (acc, seg) =>
          if (seg.encoded.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")) acc + "/{uuid}"
          else if (seg.encoded.forall(_.isDigit)) acc + "/{id}"
          else acc + s"/${seg.encoded}"
        }
        Some(classified)
      }
    }
    val headers =
      HeaderRedactor.default.copy(headersAllowedUnredacted =
        HeaderRedactor.default.headersAllowedUnredacted -- Set(ci"From", ci"Referer", ci"Location")
      )
    ServerSpanDataProvider
      .openTelemetry(redactor)
      .withRouteClassifier(routeClassifier)
      .optIntoClientPort
      .optIntoHttpRequestHeaders(headers)
      .optIntoHttpResponseHeaders(headers)
  }

  override def run: IO[Unit] =
    (for {
      config        <- Resource.eval(IO.delay(ConfigSource.default))
      appConfig     <- Resource.eval(IO.delay(config.at("app").loadOrThrow[AppConfig]))
      _             <- Resource.eval(StartupSecurityCheck.enforce(appConfig.environment, config))
      maskingConfig <- Resource.eval(IO.delay(config.at("logging").loadOrThrow[Masking.Config]))
      _             <- Resource.eval(personalDataWarning(appConfig.environment, maskingConfig).traverse_(loggerWithoutTracing.warn(_)))
      otel          <- OtelJava.autoConfigured[IO]()
      given TracerProvider[IO] = otel.tracerProvider
      given Tracer[IO] <- Resource.eval(summon[TracerProvider[IO]].get(appConfig.name))
      given MeterProvider[IO] = otel.meterProvider
      given Meter[IO] <- Resource.eval(summon[MeterProvider[IO]].get(appConfig.name))
      logFields       <- Resource.eval(LogFields.create)
      given TelemetryContext = TelemetryContext(Meter[IO], Tracer[IO], otel.underlying, Masking(maskingConfig), logFields)
      _                      = OpenTelemetryAppender.install(otel.underlying)
      application <- services(config, appConfig).releasedWithin(
                       releaseTimeout,
                       loggerWithoutTracing.warn(
                         s"Shutdown gave up waiting $releaseTimeout for the scheduler, database pool and background work to stop; exiting anyway"
                       )
                     )
      metricsOps       <- OtelMetrics.serverMetricsOps[IO]().toResource
      serverMiddleware <- ServerMiddleware.builder[IO](spanData(summon[TelemetryContext].masking)).build.toResource
      corsConfig       <- Resource.eval(IO.delay(config.at("cors").loadOrThrow[CorsConfig]))
      corsPolicy       <- Resource.eval(Cors.policy(corsConfig, appConfig.environment, application.httpConfig.baseUrl))
      _                <- EmberServerBuilder
             .default[IO]
             .withHost(application.httpConfig.host)
             .withPort(application.httpConfig.port)
             .withShutdownTimeout(application.httpConfig.shutdownTimeout)
             .withHttpWebSocketApp { wsb =>
               val httpApp = serverMiddleware.wrapHttpApp(
                 EntityLimiter.httpApp(Metrics(metricsOps)(application.routes(wsb).toHttpRoutes).orNotFound, application.httpConfig.maxRequestSize)
               )
               corsPolicy.fold(httpApp)(_(httpApp))
             }
             .build
      _ <-
        Resource.onFinalize(
          loggerWithoutTracing.info(
            s"Shutting down: the process exits within ${application.httpConfig.shutdownTimeout + exitAfterDrain} whatever is still running (drain window ${application.httpConfig.shutdownTimeout}, then up to $releaseTimeout for the scheduler, database pool and background work)"
          )
        )
    } yield application)
      .use { _ =>
        IO.never
      }
      .onError { case e => loggerWithoutTracing.error(e)("Application stopped with an error") }

  private def services(
    config: ConfigObjectSource,
    appConfig: AppConfig
  )(using
    TracerProvider[IO],
    MeterProvider[IO],
    TelemetryContext
  ): Resource[IO, ApplicationLoader] =
    for {
      httpClient <- HttpClientFs2Backend.resource[IO]()
      pgConfig   <- Resource.eval(IO.delay(config.at("pg").loadOrThrow[PgConfig]))
      transactor <- PgTransactor.resource(pgConfig, summon[TelemetryContext].masking.sqlValues)
      _          <- Resource.eval(IO.whenA(appConfig.environment == Environment.Dev)(Migrations.warnIfPending(pgConfig)))
      clock = Clock[IO]
      schedulerConfig <- Resource.eval(IO.delay(config.at("scheduler").loadOrThrow[SchedulerConfig]))
      scheduler    = Scheduler(transactor, schedulerConfig)
      cacheRuntime = CacheRuntime.scaffeine
      trustedProxies <- Resource.eval(IO.delay(RateLimiterRuntime.parseTrustedProxies(config.at("rate-limit.trusted-proxies").loadOrThrow[String])))
      rateLimiterRuntime = RateLimiterRuntime.scaffeine(trustedProxies = trustedProxies)
      storageConfig          <- Resource.eval(IO.delay(config.at("storage").loadOrThrow[StorageConfig]))
      _                      <- Resource.eval(logger.info(s"Object storage: ${storageConfig.summary}"))
      objectStoreRuntime     <- ObjectStoreRuntime.fromConfig(storageConfig)
      given Supervisor[IO]   <- Supervisor[IO]
      given SecureRandom[IO] <- Resource.eval(SecureRandom.javaSecuritySecureRandom[IO])
      eventBusRuntime       = EventBusRuntime.postgres(transactor)
      circuitBreakerRuntime = CircuitBreakerRuntime.default
      application           =
        ApplicationLoader(
          config,
          httpClient,
          transactor,
          clock,
          scheduler.client,
          cacheRuntime,
          rateLimiterRuntime,
          objectStoreRuntime,
          eventBusRuntime,
          circuitBreakerRuntime,
          runtime
        )
      _ <- scheduler.run(recurringTasks = application.recurringTasks, oneTimeTasks = application.oneTimeTasks, customTasks = application.customTasks)
      _ <- application.lifecycles.sequence_
    } yield application
}
