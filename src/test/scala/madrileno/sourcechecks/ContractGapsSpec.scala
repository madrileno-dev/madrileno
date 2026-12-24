package madrileno.sourcechecks

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.{EitherValues, LoneElement}

class ContractGapsSpec extends AnyWordSpec with Matchers with EitherValues with LoneElement {

  private def parsed(body: String): ParsedSource =
    ProjectSources.parse("ItemRouter.scala", s"class ItemRouter {\n$body\n}").value

  private def routes(body: String): List[String] = RouterSources.routes(parsed(body)).map(route => s"${route.name} at ${route.line}")

  private def codes(body: String): List[Option[String]] = RouterSources.errorCalls(parsed(body)).map(_.code)

  private val openApi =
    """openapi: 3.0.1
      |paths:
      |  /v1/items:
      |    get:
      |      summary: "get:"
      |      responses:
      |        "409":
      |          content:
      |            application/json:
      |              examples:
      |                Taken:
      |                  value:
      |                    type: result:step2-taken
      |  "/v1/items/{itemId}":
      |    get:
      |      operationId: one
      |    delete:
      |      operationId: remove
      |components:
      |  schemas:
      |    post:
      |      type: object
      |""".stripMargin

  private def gaps(
    router: String,
    routesLeftOut: Map[String, String] = Map.empty,
    codesLeftOut: Map[String, String] = Map.empty
  ): List[String] =
    ContractGaps.in(
      RouterSources.routes(parsed(router)),
      RouterSources.errorCalls(parsed(router)),
      GeneratedContract.parse(openApi),
      routesLeftOut,
      codesLeftOut
    )

  private val covered =
    """(get & path("items") & pathEndOrSingleSlash) { complete(error(Conflict, "step2-taken", "Taken")) } ~
      |  path("items" / JavaUUID.as[ItemId]) { id => get(complete(one(id))) ~ delete(complete(remove(id))) }""".stripMargin

  "Routes" should {
    "be read from directives joined with &, over several lines" in {
      routes("""(get & path(
               |  "items" / JavaUUID.as[ItemId] / "content"
               |) & pathEndOrSingleSlash) { id => complete(one(id)) }""".stripMargin) shouldBe List("GET /items/{}/content at 2")
    }

    "be read from nested directives" in {
      routes("""noStore {
               |  pathPrefix("items") {
               |    (get & pathEndOrSingleSlash) { complete(all) } ~
               |      (post & path(Segment / "copy") & entity(as[Copy])) { (id, copy) => complete(make(id, copy)) }
               |  }
               |}""".stripMargin) shouldBe List("GET /items at 4", "POST /items/{}/copy at 5")
    }

    "be read where a prefix ends next to longer paths" in {
      routes("""pathPrefix("items") {
               |  get { pathEndOrSingleSlash { complete(all) } ~ path(Segment) { id => complete(one(id)) } }
               |}""".stripMargin) shouldBe List("GET /items at 3", "GET /items/{} at 3")
      routes("""(get & pathPrefix("items" / Segment)) { id => pathEnd { complete(one(id)) } ~ path("bids") { complete(bids(id)) } }""") shouldBe
        List("GET /items/{} at 2", "GET /items/{}/bids at 2")
    }

    "be read when the method is outside the paths or inside them" in {
      routes("""get { path("a.json")(complete(a)) ~ path("b.html") { complete(b) } } ~ path("c") { put(complete(c)) }""") shouldBe
        List("GET /a.json at 2", "GET /b.html at 2", "PUT /c at 2")
    }

    "be read for each alternative joined with |" in {
      routes("""((put | patch) & (path("a") | path("b"))) { complete(ok) }""") shouldBe
        List("PUT /a at 2", "PUT /b at 2", "PATCH /a at 2", "PATCH /b at 2")
    }

    "be read from a path that the same file keeps in a val" in {
      routes(
        """val item = "items" / JavaUUID.as[ItemId]
               |val route = (get & path(item)) { id => complete(one(id)) } ~ (get & path(item / "bids")) { id => complete(bids(id)) }""".stripMargin
      ) shouldBe
        List("GET /items/{} at 3", "GET /items/{}/bids at 3")
    }

    "have no method when it isn't there to read" in {
      routes("""path("items") { complete(all) }""") shouldBe List("any method /items at 2")
      routes("""val items = path("items")
               |val route = (get & items) { complete(all) }""".stripMargin) shouldBe List("any method /items at 2")
    }

    "not be read from a prefix, which mounts other routes, nor from functions named like a method" in {
      routes("""def versioned = pathPrefix(Segment.as[Version])""") shouldBe Nil
      routes("""pathPrefix("admin") { itemRouter.routes ~ userRouter.routes }""") shouldBe Nil
      routes("""head(key).flatMap(stat => get(key))""") shouldBe Nil
      routes("""def path(name: String) = root / name
               |def read(name: String) = Files.readString(path(name))""".stripMargin) shouldBe Nil
    }
  }

  "Error codes" should {
    "be read when they are kebab-case literals, digits included" in {
      codes("""error(NotFound, "oauth2-failed", "Failed")""") shouldBe List(Some("oauth2-failed"))
      codes("""error[Unit](
              |  NotFound,
              |  typeTag = "not-found",
              |  title = "Not found"
              |)""".stripMargin) shouldBe List(Some("not-found"))
    }

    "not be read when they are computed or written another way" in {
      codes("""error(NotFound, code, "Not found")""") shouldBe List(None)
      codes("""error(NotFound, s"$kind-not-found", "Not found")""") shouldBe List(None)
      codes("""error(NotFound, "Not_Found", "Not found")""") shouldBe List(None)
    }

    "not be read from loggers, exceptions and a function of the file's own" in {
      codes("""logger.error(context, "failed"); sys.error("failed")""") shouldBe Nil
      codes("""def error(row: Int, message: String) = ImportError(row, message)
              |def parse(row: Int) = error(row, s"Malformed row $row")""".stripMargin) shouldBe Nil
    }
  }

  "The generated contract" should {
    "be read as operations and error codes" in {
      val contract = GeneratedContract.parse(openApi)
      contract.operations.map(_.name) shouldBe List("GET /v1/items", "GET /v1/items/{}", "DELETE /v1/items/{}")
      contract.errorCodes shouldBe Set("step2-taken")
    }

    "be read when a path is long enough to be written as a key of its own" in {
      GeneratedContract
        .parse("""paths:
                 |  ? "/v1/items/{itemId}"
                 |  : get:
                 |      operationId: one
                 |""".stripMargin)
        .operations
        .map(_.name) shouldBe List("GET /v1/items/{}")
    }

    "be read however large its examples are" in {
      val example = s"components:\n  examples:\n    dump:\n      value: ${"x" * 4000000}\n"
      GeneratedContract.parse(openApi.replace("components:\n", example)).operations should have size 3
    }

    "have no gap when it holds every route and code" in {
      gaps(covered) shouldBe Nil
    }

    "miss a route no spec exercises" in {
      gaps(s"""$covered ~ (post & path("items")) { complete(make) }""") shouldBe
        List("ItemRouter.scala:3 POST /items: no router spec puts this route in the contract")
    }

    "miss a route that shares its method and path with another one" in {
      val shared = gaps(s"""$covered ~ (get & path("items")) { complete(adminItems) }""")
      shared should have size 2
      all(shared) should include("GET /items: declared 2 times, in the contract 1 time(s)")
    }

    "miss an error code no spec gets" in {
      gaps(s"""$covered ~ reject(error(Gone, "step3-gone", "Gone"))""") shouldBe List(
        "ItemRouter.scala:3 step3-gone: no router spec gets this error code"
      )
    }

    "have a gap where a route or a code can't be read" in {
      gaps(s"""$covered ~ path("health") { complete(ok) }""").loneElement should include("write the method and the path")
      gaps(s"""$covered ~ reject(error(Gone, code, "Gone"))""").loneElement should include("kebab-case string literal")
    }

    "have a gap where it holds an operation no router declares" in {
      gaps("""(get & path("items")) { complete(all) } ~ (get & path("items" / Segment)) { id => complete(one(id)) }""").loneElement should
        startWith("DELETE /v1/items/{}: in the contract, but no router declares it")
    }

    "hold a route that is mounted without a version, and take it for no other route" in {
      def webhookGaps(router: String) = ContractGaps.in(
        RouterSources.routes(parsed(router)),
        Nil,
        GeneratedContract(List(Operation("GET", List("webhooks", "status"))), Set.empty),
        Map.empty,
        Map.empty
      )
      webhookGaps("""(get & path("webhooks" / "status")) { complete(ok) }""") shouldBe Nil
      webhookGaps("""(get & path("webhooks" / "status")) { complete(ok) } ~ (get & path("status")) { complete(ok) }""") shouldBe
        List("ItemRouter.scala:2 GET /status: no router spec puts this route in the contract")
    }

    "hold a route that another file mounts under a longer prefix" in {
      def shopGaps(router: String) = ContractGaps.in(
        RouterSources.routes(parsed(router)),
        Nil,
        GeneratedContract(List(Operation("GET", List("v1", "shops", "{}", "items", "{}"))), Set.empty),
        Map.empty,
        Map.empty
      )
      shopGaps("""(get & path("items" / Segment)) { id => complete(one(id)) }""") shouldBe Nil
      shopGaps("""(get & path("items" / Segment)) { id => complete(one(id)) } ~ (get & path(Segment)) { id => complete(shop(id)) }""") shouldBe
        List("ItemRouter.scala:2 GET /{}: no router spec puts this route in the contract")
    }

    "leave out what is listed, and only while it is missing" in {
      val router = s"""$covered ~ (post & path("items")) { complete(error(Gone, "step3-gone", "Gone")) }"""
      gaps(router, Map("POST /items" -> "a reason"), Map("step3-gone" -> "a reason")) shouldBe Nil
      gaps(covered, Map("POST /items" -> "a reason"), Map("step3-gone" -> "a reason")).map(_.takeWhile(_ != ':')) shouldBe
        List("POST /items", "step3-gone")
      gaps(s"""$covered ~ path("mcp") { server.route }""", Map("any method /mcp" -> "a reason")) shouldBe Nil
      gaps(
        """(get & path("items")) { complete(error(Conflict, "step2-taken", "Taken")) } ~ (get & path("items" / Segment)) { id => complete(one(id)) }""",
        Map("DELETE /v1/items/{}" -> "a reason")
      ) shouldBe Nil
    }
  }
}
