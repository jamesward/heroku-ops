package herokuops

import com.jamesward.zio_http_guard.guard.*
import zio.*
import zio.http.*

/** heroku-ops' configuration of zio-http-guard (zen-of-projects "An abuse guard in front of every public route").
  *
  * It wraps `/mcp` and every path that isn't a route ([[unmatched]]), outermost, with the request id and the MCP request log inside it
  * ([[apply]]), so those lines carry `request_id` and the guard's `client_ip`, `guard_tier` and `guard_reason`.
  * - `probe`: a scanner path (`/.env`, `*.php`, `/wp-admin`; `Probe.suspectPath`) is a `404` and flags the client for `GUARD_FLAG_FOR`,
  *   judged without `.well-known` segments, so an MCP client's OAuth discovery (`/mcp/.well-known/oauth-protected-resource`) isn't one.
  * - `client-hints` blocks requests whose Chrome client hints contradict their User-Agent.
  * - No budget (`NewKeyPerClient`): nothing an anonymous caller can reach is costly. Without the token `/mcp` answers only the handshake
  *   (`StaticBearer`, `open = Handshake`); `probe_now`, the one tool that makes a request, needs the token.
  *
  * The routes in `OpsRoutes` (`/drain`, `/hook`, `/alarm`, `/health`) aren't guarded ([[HerokuOps.app]]): Logplex's drains and Heroku's
  * webhooks come at high volume from Heroku's shared addresses, heroku-ops requests its own `/alarm` once a second during an alarm and
  * `/health` once a minute from its dyno's shared egress address, and a client flagged on any of those addresses would lose logs
  * (Logplex drops a batch after a few retries), webhooks, the alarm or the probe. `/drain` and `/hook` check a per-app HMAC before any
  * work, so none of them is costly either.
  *
  * Thresholds, actions and the mode are `GUARD_*` config vars (zio-http-guard's README). */
object HerokuOpsGuard:

  // OAuth / OIDC discovery also asks under the endpoint, which `Probe.suspectPath` allows only as the first segment; a probe flags the
  // whole client, so judge the path without its `.well-known` segments.
  private def isProbe(path: Path): Boolean =
    Probe.suspectPath(path.segments.filterNot(_ == ".well-known").foldLeft(Path.root)(_ / _))

  def make: ZIO[Scope, Config.Error, Guard] =
    ZIO.config(GuardConfig.config()).flatMap(Guard.make(_, Chunk(Probe.path(isProbe), ClientHints.detector)))

  val layer: ZLayer[Any, Config.Error, Guard] = ZLayer.scoped(make)

  /** A `404` for any path that isn't a route, so the guard judges scanners' paths too: an unmatched request never reaches a route's
    * middleware. */
  val unmatched: Routes[Any, Response] = Routes(RoutePattern.any -> Handler.notFound)

  /** `routes` and [[unmatched]] behind the guard, with the request id inside it. */
  def apply[Env](routes: Routes[Env, Response]): Routes[Env & Guard, Response] =
    (routes ++ unmatched) @@ OpsRoutes.requestId @@ Guard.fromEnvironment
