package architecture

class ExtractorSuite extends munit.FunSuite {
  test("metrics count owned tables and events") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule"),
        Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule"),
        Fixtures.src("user/repositories/R.scala", "package app.user.repositories\nobject UserRowTable extends Table[UserRow](\"user\")"),
        Fixtures.src(
          "user/domain/E.scala",
          "package app.user.domain\nobject E {\n  given DomainEventDescriptor[E] = DomainEventDescriptor(\"e.v1\", \"user\", _.id)\n}"
        )
      )
    )
    assertEquals(model.modules.size, 1)
    val user = model.modules.head
    assertEquals((user.metrics.tablesOwned, user.metrics.eventsOwned), (1, 1))
    assertEquals(model.warnings, Nil)
  }

  test("a *Module trait in main/ belongs to the composition root, not to a module of its own") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule with SeedModule"),
        Fixtures.src("main/SeedModule.scala", "package app.main\ntrait SeedModule {\n  lazy val clock: Clock = Clock.system\n}"),
        Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule {\n  def clock: Clock\n}")
      )
    )
    assertEquals(model.modules.map(_.id), List("user"))
    assertEquals(model.warnings, Nil)
  }

  test("references explained by wiring: the member's type, its supertypes, its public signatures and wildcards of their layer") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends FlagModule with ShopModule"),
        Fixtures.src("flag/FlagModule.scala", "package app.flag\ntrait FlagModule {\n  lazy val flags: FlagServiceLive = ???\n}"),
        Fixtures.src(
          "flag/services/FlagService.scala",
          "package app.flag.services\ntrait FlagService\nenum FlagResult { case On, Off }\nclass FlagServiceLive extends FlagService {\n  def check(id: FlagId): IO[FlagResult] = ???\n  private def secret(x: Hidden): Unit = ()\n}\nobject FlagHelpers"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.flag.services.FlagServiceLive\ntrait ShopModule {\n  lazy val flags: FlagServiceLive\n}"
        ),
        Fixtures.src(
          "shop/services/S.scala",
          "package app.shop.services\nimport app.flag.services.{FlagService, FlagHelpers, FlagResult, Hidden}\nclass S(f: FlagService)"
        ),
        Fixtures.src("shop/services/T.scala", "package app.shop.services\nimport app.flag.services.*\nclass T")
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sorted(using Ordering.by[(String, Option[Explanation]), String](_._1)),
      List(
        "*"               -> Some(Explanation.Wiring),
        "FlagHelpers"     -> None,
        "FlagResult"      -> Some(Explanation.Wiring),
        "FlagService"     -> Some(Explanation.Wiring),
        "FlagServiceLive" -> Some(Explanation.Wiring),
        "Hidden"          -> None
      )
    )
  }

  test("event types are explained wherever they live, and are not cake bypasses") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule with ShopModule"),
        Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule"),
        Fixtures.src(
          "user/services/UserGone.scala",
          "package app.user.services\nfinal case class UserGone(id: Id)\nobject UserGone {\n  given DomainEventDescriptor[UserGone] = DomainEventDescriptor(\"user-gone.v1\", \"user\", _.id)\n}"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.user.services.UserGone\ntrait ShopModule {\n  override abstract def outboxSubscriptions = super.outboxSubscriptions :+ OutboxSubscription[UserGone](\"shop\")(h)\n}"
        )
      )
    )
    assertEquals(model.references.map(r => r.symbol -> r.explainedBy), List("UserGone" -> Some(Explanation.Event)))
    assertEquals(ArchMetrics.of(model).cakeBypasses, 0)
  }

  test("type arguments of a wired member are explained too") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends CacheModule with ShopModule"),
        Fixtures.src("cache/CacheModule.scala", "package app.cache\ntrait CacheModule {\n  lazy val cache: Cache[FooKey, FooValue] = ???\n}"),
        Fixtures.src("cache/services/Foo.scala", "package app.cache.services\nfinal case class FooKey(id: Int)\nfinal case class FooValue(v: Int)"),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.cache.services.{FooKey, FooValue}\ntrait ShopModule {\n  lazy val cache: Cache[FooKey, FooValue]\n}"
        )
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1),
      List("FooKey" -> Some(Explanation.Wiring), "FooValue" -> Some(Explanation.Wiring))
    )
  }

  test("the object that encloses an event type is explained as an event") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule with ShopModule"),
        Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule"),
        Fixtures.src(
          "user/services/UserEvent.scala",
          "package app.user.services\nobject UserEvent {\n  final case class Deleted(id: Id)\n  given DomainEventDescriptor[UserEvent.Deleted] = DomainEventDescriptor(\"user-deleted.v1\", \"user\", _.id)\n}"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.user.services.UserEvent\ntrait ShopModule {\n  override abstract def outboxSubscriptions = super.outboxSubscriptions :+ OutboxSubscription[UserEvent.Deleted](\"shop\")(h)\n}"
        )
      )
    )
    assertEquals(model.references.map(r => r.symbol -> r.explainedBy), List("UserEvent" -> Some(Explanation.Event)))
    assertEquals(ArchMetrics.of(model).cakeBypasses, 0)
  }

  private def portProject(shopModule: String, more: SourceFile*): ArchModel = {
    val replaced = more.map(_.packagePath).toSet
    Extractor.extract(
      Fixtures.project(
        (List(
          Fixtures.src(
            "main/ApplicationLoader.scala",
            "package app.main\nclass ApplicationLoader extends ShopModule with StockModule {\n  lazy val orderUsage: OrderUsage = new StockUsage\n  lazy val checks: OrderChecks = OrderChecks.of(new StockCheck)\n}"
          ),
          Fixtures.src("shop/ShopModule.scala", shopModule),
          Fixtures.src(
            "shop/services/OrderUsage.scala",
            "package app.shop.services\nenum UsageKind { case Parcels }\ntrait OrderUsage {\n  def of(id: OrderId): DB[Set[UsageKind]]\n}\nobject OrderHelpers"
          ),
          Fixtures.src(
            "shop/services/OrderChecks.scala",
            "package app.shop.services\ntrait OrderCheck {\n  def unmet(id: OrderId): DB[List[String]]\n}\nfinal class OrderChecks(parts: List[OrderCheck])\nobject OrderChecks {\n  def of(parts: OrderCheck*): OrderChecks = new OrderChecks(parts.toList)\n}"
          ),
          Fixtures.src("stock/StockModule.scala", "package app.stock\ntrait StockModule")
        ).filterNot(file => replaced(file.packagePath)) ++ more)*
      )
    )
  }

  private def explanations(model: ArchModel): List[(String, Option[Explanation])] =
    model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1)

  private val asksForUsage = "package app.shop\ntrait ShopModule {\n  lazy val orderUsage: OrderUsage\n  lazy val checks: OrderChecks\n}"

  test("a port, which a module asks for and another implements, is explained with the types in its signatures") {
    val model = portProject(
      asksForUsage,
      Fixtures.src(
        "stock/services/StockUsage.scala",
        "package app.stock.services\nimport app.shop.services.{OrderHelpers, OrderUsage, UsageKind}\nclass StockUsage extends OrderUsage {\n  def of(id: OrderId): DB[Set[UsageKind]] = ???\n}"
      )
    )
    assertEquals(
      explanations(model),
      List("OrderHelpers" -> None, "OrderUsage" -> Some(Explanation.Port), "UsageKind" -> Some(Explanation.Signature))
    )
    assertEquals(ArchMetrics.of(model).cakeBypasses, 1)
  }

  test("a part of what a module asks for is a port too") {
    val model = portProject(
      asksForUsage,
      Fixtures.src(
        "stock/services/StockCheck.scala",
        "package app.stock.services\nimport app.shop.services.OrderCheck\nclass StockCheck extends OrderCheck {\n  def unmet(id: OrderId): DB[List[String]] = ???\n}"
      )
    )
    assertEquals(explanations(model), List("OrderCheck" -> Some(Explanation.Port)))
  }

  test("a trait nobody asks for, and a port used without implementing it, are not explained") {
    val implementing = Fixtures.src(
      "stock/services/StockUsage.scala",
      "package app.stock.services\nimport app.shop.services.OrderUsage\nclass StockUsage extends OrderUsage"
    )
    val using = Fixtures.src(
      "stock/services/StockReport.scala",
      "package app.stock.services\nimport app.shop.services.OrderUsage\nclass StockReport(usage: OrderUsage)"
    )
    assertEquals(explanations(portProject("package app.shop\ntrait ShopModule", implementing)), List("OrderUsage" -> None))
    assertEquals(explanations(portProject(asksForUsage, using)), List("OrderUsage" -> None))
  }

  test("a trait of the implementing module with a port's name doesn't explain the port") {
    val model = portProject(
      asksForUsage,
      Fixtures.src("stock/services/Own.scala", "package app.stock.services\ntrait OrderUsage\nclass StockUsage extends OrderUsage"),
      Fixtures.src(
        "stock/routers/StockRouter.scala",
        "package app.stock.routers\nimport app.shop.services.OrderUsage\nclass StockRouter(usage: OrderUsage)"
      )
    )
    assertEquals(explanations(model), List("OrderUsage" -> None))
  }

  test("a port imported under another name is explained") {
    val model = portProject(
      asksForUsage,
      Fixtures.src(
        "stock/services/StockUsage.scala",
        "package app.stock.services\nimport app.shop.services.OrderUsage as ShopUsage\nclass StockUsage extends ShopUsage"
      )
    )
    assertEquals(explanations(model), List("OrderUsage" -> Some(Explanation.Port)))
  }

  test("a port nested in the companion of what a module asks for is explained by the object that encloses it") {
    val model = portProject(
      "package app.shop\ntrait ShopModule {\n  lazy val access: FileAccess\n}",
      Fixtures.src(
        "shop/services/FileAccess.scala",
        "package app.shop.services\ntrait FileAccess {\n  def mayRead(id: FileId): IO[Boolean]\n}\nobject FileAccess {\n  trait Part {\n    def purpose: Purpose\n  }\n  def of(parts: Part*): FileAccess = ???\n}"
      ),
      Fixtures.src(
        "stock/services/StockFiles.scala",
        "package app.stock.services\nimport app.shop.services.FileAccess\nclass StockFiles extends FileAccess.Part"
      )
    )
    assertEquals(explanations(model), List("FileAccess" -> Some(Explanation.Port)))
  }

  private val checkProvider = Fixtures.src(
    "shop/services/OrderCheckProvider.scala",
    "package app.shop.services\ntrait OrderCheckProvider {\n  def orderChecks: List[OrderCheck] = Nil\n}"
  )

  private val stockChecks = List(
    checkProvider,
    Fixtures.src(
      "stock/StockModule.scala",
      "package app.stock\nimport app.shop.services.OrderCheckProvider\nimport app.stock.services.StockCheck\ntrait StockModule extends OrderCheckProvider {\n  override def orderChecks = super.orderChecks :+ wire[StockCheck]\n}"
    ),
    Fixtures.src(
      "stock/services/StockCheck.scala",
      "package app.stock.services\nimport app.shop.services.OrderCheck\nclass StockCheck extends OrderCheck {\n  def unmet(id: OrderId): DB[List[String]] = ???\n}"
    )
  )

  test("a port that modules answer through a provider of the module that asks is explained, and so is the provider") {
    val model = portProject(
      "package app.shop\nimport app.shop.services.OrderCheckProvider\ntrait ShopModule extends AuthRouteProvider with OrderCheckProvider",
      stockChecks*
    )
    assertEquals(explanations(model), List("OrderCheck" -> Some(Explanation.Port), "OrderCheckProvider" -> Some(Explanation.Signature)))
    assertEquals(ArchMetrics.of(model).cakeBypasses, 0)
  }

  test("a provider that the module declaring it doesn't extend asks for nothing") {
    assertEquals(
      explanations(portProject("package app.shop\ntrait ShopModule extends AuthRouteProvider", stockChecks*)),
      List("OrderCheck" -> None, "OrderCheckProvider" -> None)
    )
  }

  private val definesUsage = List(
    Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends ShopModule with StockModule"),
    Fixtures.src(
      "stock/StockModule.scala",
      "package app.stock\nimport app.shop.services.OrderUsage\nimport app.stock.services.StockUsage\ntrait StockModule {\n  lazy val orderUsage: OrderUsage = wire[StockUsage]\n}"
    ),
    Fixtures.src(
      "stock/services/StockUsage.scala",
      "package app.stock.services\nimport app.shop.services.OrderUsage\nclass StockUsage extends OrderUsage"
    )
  )

  test("a port that another module's trait defines doesn't make the module that asks depend on that module") {
    val model =
      portProject("package app.shop\nimport app.shop.services.OrderUsage\ntrait ShopModule {\n  lazy val orderUsage: OrderUsage\n}", definesUsage*)
    assertEquals(model.wirings, List(Wiring("orderUsage", "shop", Provider.FromImplementation("stock"))))
    assertEquals(explanations(model), List("OrderUsage" -> Some(Explanation.Port)))
    assertEquals(ModuleGraph.of(model).pairs, List("stock" -> "shop"))
    assertEquals(ArchDiff.edges(model).filterNot(_.kind == EdgeKind.Reference), Set(Edge(EdgeKind.Port, "module:shop", "module:stock", "OrderUsage")))
    assertEquals(model.warnings, Nil)
  }

  test("a port that another module's trait implements in place is explained too") {
    val model = portProject(
      "package app.shop\nimport app.shop.services.OrderUsage\ntrait ShopModule {\n  lazy val orderUsage: OrderUsage\n}",
      Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends ShopModule with StockModule"),
      Fixtures.src(
        "stock/StockModule.scala",
        "package app.stock\nimport app.shop.services.OrderUsage\ntrait StockModule {\n  lazy val orderUsage: OrderUsage = id => IO.pure(Set.empty)\n}"
      )
    )
    assertEquals(explanations(model), List("OrderUsage" -> Some(Explanation.Port)))
  }

  test("a member of the provider's own type is a dependency on the provider, also when the consumer declares a trait of that name") {
    val model = portProject(
      "package app.shop\nimport app.stock.domain.OrderUsage\ntrait ShopModule {\n  lazy val orderUsage: OrderUsage\n}",
      Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends ShopModule with StockModule"),
      Fixtures.src(
        "stock/StockModule.scala",
        "package app.stock\nimport app.stock.domain.OrderUsage\ntrait StockModule {\n  lazy val orderUsage: OrderUsage = new OrderUsage\n}"
      ),
      Fixtures.src("stock/domain/OrderUsage.scala", "package app.stock.domain\nclass OrderUsage")
    )
    assertEquals(model.wirings, List(Wiring("orderUsage", "shop", Provider.FromModule("stock"))))
  }

  test("an unclassified item found twice is listed and counted once") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule"),
        Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule"),
        Fixtures.src(
          "user/services/UserService.scala",
          "package app.user.services\nclass UserService(outbox: Outbox) {\n  def a(ev: Any) = outbox.publishTransactionally(ev)\n  def b(ev: Any) = outbox.publishTransactionally(ev)\n}"
        )
      )
    )
    assertEquals(model.unclassified.map(_.key), List("outbox-publish:user/services/UserService.scala:UserService:ev"))
    assertEquals(ArchMetrics.of(model).drift, 1)
  }

  test("a file in the root package belongs to the platform, labelled as the root package") {
    val files = Fixtures.parsed(
      Fixtures.src("user/UserModule.scala", "package app.user\ntrait UserModule"),
      Fixtures.src("Seeds.scala", "package app\nobject Seeds")
    )
    assertEquals(Ownership.of(files).ownerOf("").label, "platform (root package)")
  }

  test("a type a wired class exposes through a public val is explained by the wiring") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends FlagModule with ShopModule"),
        Fixtures.src("flag/FlagModule.scala", "package app.flag\ntrait FlagModule {\n  lazy val flagService: FlagService = wire[FlagService]\n}"),
        Fixtures.src(
          "flag/services/FlagService.scala",
          "package app.flag.services\nfinal case class FlagConfig(on: Boolean)\nclass FlagService {\n  val config: FlagConfig = FlagConfig(true)\n}"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.flag.services.{FlagConfig, FlagService}\ntrait ShopModule {\n  lazy val flagService: FlagService\n}"
        )
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1),
      List("FlagConfig" -> Some(Explanation.Wiring), "FlagService" -> Some(Explanation.Wiring))
    )
  }

  test("a type a wired class exposes through a constructor val, or a case class field, is explained by the wiring") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule with ShopModule"),
        Fixtures.src(
          "user/UserModule.scala",
          "package app.user\ntrait UserModule {\n  lazy val userService: UserService = wire[UserService]\n  lazy val userConfig: UserConfig = ???\n}"
        ),
        Fixtures.src(
          "user/services/UserService.scala",
          "package app.user.services\nclass PriceCalculator\nclass Limits\nclass UserService(val calculator: PriceCalculator)\nfinal case class UserConfig(limits: Limits)"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.user.services.{Limits, PriceCalculator, UserConfig, UserService}\ntrait ShopModule {\n  lazy val userService: UserService\n  lazy val userConfig: UserConfig\n}"
        )
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1),
      List(
        "Limits"          -> Some(Explanation.Wiring),
        "PriceCalculator" -> Some(Explanation.Wiring),
        "UserConfig"      -> Some(Explanation.Wiring),
        "UserService"     -> Some(Explanation.Wiring)
      )
    )
  }

  test("private and protected constructor vals and a case class's later parameter lists aren't exposed, and a var is") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends UserModule with ShopModule"),
        Fixtures.src(
          "user/UserModule.scala",
          "package app.user\ntrait UserModule {\n  lazy val userService: UserService = wire[UserService]\n  lazy val userConfig: UserConfig = ???\n}"
        ),
        Fixtures.src(
          "user/services/UserService.scala",
          "package app.user.services\nclass Calc\nclass Secret\nclass Counter\nclass Extra\nclass UserService(private val calc: Calc, protected val secret: Secret, var counter: Counter)\nfinal case class UserConfig(id: String)(extra: Extra)"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.user.services.{Calc, Counter, Extra, Secret, UserConfig, UserService}\ntrait ShopModule {\n  lazy val userService: UserService\n  lazy val userConfig: UserConfig\n}"
        )
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1),
      List(
        "Calc"        -> None,
        "Counter"     -> Some(Explanation.Wiring),
        "Extra"       -> None,
        "Secret"      -> None,
        "UserConfig"  -> Some(Explanation.Wiring),
        "UserService" -> Some(Explanation.Wiring)
      )
    )
  }

  test("a type a wired class exposes through a public var is explained by the wiring") {
    val model = Extractor.extract(
      Fixtures.project(
        Fixtures.src("main/ApplicationLoader.scala", "package app.main\nclass ApplicationLoader extends FlagModule with ShopModule"),
        Fixtures.src("flag/FlagModule.scala", "package app.flag\ntrait FlagModule {\n  lazy val flagService: FlagService = wire[FlagService]\n}"),
        Fixtures.src(
          "flag/services/FlagService.scala",
          "package app.flag.services\nfinal case class FlagState(on: Boolean)\nclass FlagService {\n  var state: FlagState = FlagState(true)\n}"
        ),
        Fixtures.src(
          "shop/ShopModule.scala",
          "package app.shop\nimport app.flag.services.{FlagService, FlagState}\ntrait ShopModule {\n  lazy val flagService: FlagService\n}"
        )
      )
    )
    assertEquals(
      model.references.map(r => r.symbol -> r.explainedBy).sortBy(_._1),
      List("FlagService" -> Some(Explanation.Wiring), "FlagState" -> Some(Explanation.Wiring))
    )
  }
}
