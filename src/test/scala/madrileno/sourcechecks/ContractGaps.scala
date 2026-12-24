package madrileno.sourcechecks

private[sourcechecks] object ContractGaps {
  def in(
    routes: List[DeclaredRoute],
    errors: List[ErrorCall],
    contract: GeneratedContract,
    routesLeftOut: Map[String, String],
    codesLeftOut: Map[String, String]
  ): List[String] = {
    val declared = routes.flatMap(route => route.method.map(method => Operation(method, route.path) -> route)).groupMap(_._1)(_._2)

    val withoutMethod = routes.filter(_.method.isEmpty).map { route =>
      route.name -> (s"${at(route)}: write the method and the path as directives of the route, like (get & path(...)), " +
        "so that it can be found in the contract")
    }
    val untested = declared.toList
      .flatMap { case (route, places) =>
        val inContract = contract.operations.count(serves(_, route))
        if (inContract >= places.size) Nil
        else if (inContract == 0) places.map(place => place -> s"${at(place)}: no router spec puts this route in the contract")
        else
          places.map { place =>
            place -> (s"${at(place)}: declared ${places.size} times, in the contract $inContract time(s). Routes under different prefixes, " +
              "such as v1 and admin, need a router spec each. Routes that differ only in their parameters share one operation: leave them out")
          }
      }
      .sortBy { case (place, _) => (place.source, place.line) }
      .map { case (place, gap) => place.name -> gap }
    val undeclared = contract.operations.filterNot(operation => declared.keys.exists(serves(operation, _))).map { operation =>
      operation.name -> (s"${operation.name}: in the contract, but no router declares it. Write its path in the router with literals; " +
        "if the route is gone, run testFull to generate the contract again")
    }
    val routeGaps = withoutMethod ++ untested ++ undeclared

    val computedCodes = errors.filter(_.code.isEmpty).map { call =>
      s"${call.source}:${call.line} error(...): pass the code as a kebab-case string literal, so that it can be found in the contract"
    }
    val codeGaps = errors.flatMap { call =>
      call.code.filterNot(contract.errorCodes).map(code => code -> s"${call.source}:${call.line} $code: no router spec gets this error code")
    }

    val stale = (routesLeftOut.keySet -- routeGaps.map(_._1)) ++ (codesLeftOut.keySet -- codeGaps.map(_._1))

    without(routesLeftOut, routeGaps) ++ computedCodes ++ without(codesLeftOut, codeGaps) ++
      stale.toList.sorted.map(name => s"$name: listed as left out of the contract, but it isn't missing from it. Remove it from the list")
  }

  private def at(route: DeclaredRoute): String = s"${route.source}:${route.line} ${route.name}"

  private def serves(operation: Operation, route: Operation): Boolean =
    operation.method == route.method && (operation.path == route.path || operation.path.drop(1) == route.path)

  private def without(leftOut: Map[String, String], gaps: List[(String, String)]): List[String] =
    gaps.collect { case (name, gap) if !leftOut.contains(name) => gap }
}
