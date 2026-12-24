package madrileno.sourcechecks

import java.nio.file.{Files, Paths}

object VerifyContract {
  private val openApi = Paths.get("target/baklava/openapi/openapi.yml")

  private val routesLeftOut: Map[String, String] = Map(
    "GET /jobs.json"        -> "a report for operators, tested in SchedulerAdminRouterSpec",
    "GET /jobs.html"        -> "a page for operators, tested in SchedulerAdminRouterSpec",
    "GET /mail-previews"    -> "a page served in dev only",
    "GET /mail-previews/{}" -> "a page served in dev only"
  )

  private val codesLeftOut: Map[String, String] = Map("heapdump-not-supported" -> "needs a JVM without the HotSpot diagnostics")

  def main(args: Array[String]): Unit =
    verify match {
      case Right(summary) => println(summary)
      case Left(problem)  =>
        Console.err.println(problem)
        sys.exit(1)
    }

  private def verify: Either[String, String] =
    for {
      _       <- Either.cond(Files.exists(openApi), (), s"$openApi is missing; run testFull first so baklava regenerates it")
      sources <- ProjectSources.main
      routes = sources.flatMap(RouterSources.routes)
      errors = sources.flatMap(RouterSources.errorCalls)
      gaps   = ContractGaps.in(routes, errors, GeneratedContract.parse(Files.readString(openApi)), routesLeftOut, codesLeftOut)
      _ <- Either.cond(gaps.isEmpty, (), gaps.mkString("Routers and the generated contract disagree:\n  ", "\n  ", ""))
    } yield s"The generated contract covers the routers: ${routes.size} routes (${routesLeftOut.size} left out on purpose), " +
      s"${errors.flatMap(_.code).distinct.size} error codes (${codesLeftOut.size} left out on purpose)"
}
