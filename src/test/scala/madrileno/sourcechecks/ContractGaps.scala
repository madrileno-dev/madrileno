package madrileno.sourcechecks

private[sourcechecks] object ContractGaps {
  def in(
    routes: List[DeclaredRoute],
    errors: List[ErrorCall],
    contract: GeneratedContract,
    routesLeftOut: Map[String, String],
    codesLeftOut: Map[String, String]
  ): List[String] = {
    val withoutMethod = routes.filter(_.method.isEmpty).map { route =>
      s"${route.source}:${route.line} ${route.name}: write the method and the path as directives of the route, like (get & path(...)), " +
        "so that it can be found in the contract"
    }

    val inContract    = contract.operations.groupBy(mounted)
    val inRouters     = routes.flatMap(route => route.method.map(method => Operation(method, route.path) -> route)).groupMap(_._1)(_._2)
    val missingRoutes = inRouters.toList
      .collect { case (operation, declared) if declared.sizeIs > inContract.getOrElse(operation, Nil).size => declared }
      .flatten
      .sortBy(route => (route.source, route.line))
    val untestedRoutes = missingRoutes.filterNot(route => routesLeftOut.contains(route.name)).map { route =>
      s"${route.source}:${route.line} ${route.name}: no router spec puts this route in the contract"
    }
    val undeclared = contract.operations.filterNot(operation => inRouters.contains(mounted(operation))).map { operation =>
      s"${operation.name}: in the contract, but no router declares it. Write its path in the router with literals; " +
        "if the route is gone, run testFull to generate the contract again"
    }

    val computedCodes = errors.filter(_.code.isEmpty).map { call =>
      s"${call.source}:${call.line} error(...): pass the code as a kebab-case string literal, so that it can be found in the contract"
    }
    val missingCodes  = errors.flatMap(call => call.code.filterNot(contract.errorCodes).map(_ -> call))
    val untestedCodes = missingCodes.collect {
      case (code, call) if !codesLeftOut.contains(code) => s"${call.source}:${call.line} $code: no router spec gets this error code"
    }

    val stale = (routesLeftOut.keySet -- missingRoutes.map(_.name)) ++ (codesLeftOut.keySet -- missingCodes.map(_._1))

    withoutMethod ++ untestedRoutes ++ undeclared ++ computedCodes ++ untestedCodes ++
      stale.toList.sorted.map(name => s"$name: listed as left out of the contract, but it isn't missing from it. Remove it from the list")
  }

  private def mounted(operation: Operation): Operation = operation.copy(path = operation.path.drop(1))
}
