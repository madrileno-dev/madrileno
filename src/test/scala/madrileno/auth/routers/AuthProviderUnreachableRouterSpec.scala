package madrileno.auth.routers

import cats.effect.IO
import madrileno.auth.domain.{FirebaseJwt, Provider}
import madrileno.auth.routers.dto.{AuthWithFirebaseRequest, AuthWithOidcRequest}
import madrileno.auth.services.{AuthVerifiers, ExternalAuthVerifier}
import madrileno.support.{BaseRouteSpec, TestApplicationLoader}
import madrileno.utils.http.Error
import madrileno.utils.json.JsonProtocol.*
import org.http4s.Method.*
import org.http4s.Status.*
import pl.iterators.stir.server.Route

import java.net.{ConnectException, URI}

class AuthProviderUnreachableRouterSpec extends BaseRouteSpec with TestApplicationLoader {

  override def route: Route = application.routes(wsb)

  override protected def testAuthVerifiers: AuthVerifiers = {
    val unreachable: ExternalAuthVerifier = _ => IO.raiseError(new ConnectException("Connection refused"))
    AuthVerifiers(Map(Provider.Firebase -> unreachable, Provider("test-oidc") -> unreachable))
  }

  private val code = Some(URI.create("result:provider-unreachable"))

  path("/v1/auth/firebase")(
    supports(
      POST,
      description = "Authenticate with Firebase JWT token",
      summary = "Exchange Firebase token for internal JWT and refresh token",
      tags = Seq("Auth")
    )(
      onRequest(body = AuthWithFirebaseRequest(FirebaseJwt("test-token")))
        .respondsWith[Error[Unit]](ServiceUnavailable, description = "Firebase's signing keys can't be fetched right now")
        .assert(ctx => ctx.performRequest(allRoutes).body.`type` shouldBe code)
    )
  )

  path("/v1/auth/oidc/{provider}")(
    supports(
      POST,
      description =
        "Authenticate with an OIDC ID token. The frontend completes the Authorization Code + PKCE flow against the provider; the backend verifies the resulting `id_token` against the provider's JWKS and issues an internal JWT + refresh token. The `{provider}` segment is the name configured under `oidc.providers` (or via `OIDC_PROVIDER_NAME`).",
      summary = "Exchange an OIDC ID token for an internal JWT and refresh token",
      pathParameters = p[String]("provider"),
      tags = Seq("Auth")
    )(
      onRequest(body = AuthWithOidcRequest("test-token"), pathParameters = "test-oidc")
        .respondsWith[Error[Unit]](ServiceUnavailable, description = "The provider's signing keys can't be fetched right now")
        .assert(ctx => ctx.performRequest(allRoutes).body.`type` shouldBe code)
    )
  )
}
