package herokuops

import com.jamesward.zio_http_guard.guard.Guard
import zio.*
import zio.http.*
import zio.test.*

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** `HerokuOpsGuard` on the real routes (`HerokuOps.app`), with requests from an address the way Heroku's router sends them. */
object GuardSpec extends ZIOSpecDefault:
  private val master = "test-master"
  private val app = AppName.parse("webjars").toOption.get
  private val watched = Watched(app, "webjars/webjars", "https://www.webjars.org", "/", None)

  private val settings = ZLayer.succeed(Settings("http://unused", master))
  private val layer: ZLayer[Any, Throwable, Ops & Settings & Guard] =
    settings ++ (settings ++ Client.default >>> Ops.live) ++ HerokuOpsGuard.layer

  private val setup = ZIO.serviceWithZIO[Ops](_.state.update(_.copy(watched = Map(app -> watched))))

  // the guard identifies a client by X-Forwarded-For (Heroku's router appends it); a request without it isn't judged
  private def from(ip: String, request: Request): Request = request.addHeader("X-Forwarded-For", ip)

  private def send(request: Request) = HerokuOps.app.runZIO(request)

  private def get(ip: String, path: Path) = send(from(ip, Request.get(URL(path))))

  private def mcp(ip: String, method: String, params: String = "{}") =
    val body = s"""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}"""
    val request = Request.post(URL(Path.root / "mcp"), Body.fromString(body))
      .addHeaders(Headers("Content-Type", "application/json") ++ Headers("Accept", "application/json, text/event-stream"))
    send(from(ip, request)).flatMap(r => r.body.asString.map(r.status.code -> _))

  private val initParams = """{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"t","version":"1"}}"""

  private def isHandshake(answer: (Int, String)) = answer._1 == 200 && answer._2.contains("\"serverInfo\"")

  private val crash = "<190>1 2026-11-03T05:41:00+00:00 host heroku web.1 - State changed from up to crashed"
  private val drainBody = s"${crash.getBytes(UTF_8).length} $crash".getBytes(UTF_8)
  private val drainAuth = "Basic " + Base64.getEncoder.encodeToString(s"drain:${Secrets.derive(master, Secrets.Kind.Drain, app)}".getBytes(UTF_8))

  private val hookBody = """{"resource":"release","action":"update","data":{"version":3,"status":"succeeded","description":"d"}}""".getBytes(UTF_8)
  private val hookSignature =
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(Secrets.derive(master, Secrets.Kind.Hook, app).getBytes(UTF_8), "HmacSHA256"))
    Base64.getEncoder.encodeToString(mac.doFinal(hookBody))

  private def drain(ip: String) =
    send(from(ip, Request.post(URL(Path.root / "drain").addQueryParam("app", app.value), Body.fromArray(drainBody)).addHeader("Authorization", drainAuth)))

  private def hook(ip: String) =
    send(from(ip, Request.post(URL(Path.root / "hook").addQueryParam("app", app.value), Body.fromArray(hookBody))
      .addHeader("Heroku-Webhook-Hmac-SHA256", hookSignature)))

  def spec = suite("guard")(
    test("a probe path is a 404 and flags the client: its MCP requests are then blocked, other clients' still answered") {
      for
        probe <- get("10.0.0.1", Path.root / ".env")
        after <- mcp("10.0.0.1", "initialize", initParams)
        other <- mcp("10.0.0.2", "initialize", initParams)
      yield assertTrue(probe.status.code == 404, !isHandshake(after), isHandshake(other))
    },
    test("MCP's OAuth discovery under /mcp/.well-known and a path that isn't a route are refused without flagging the client") {
      for
        discovery <- get("10.0.0.3", Path.root / "mcp" / ".well-known" / "oauth-protected-resource")
        rootDiscovery <- get("10.0.0.3", Path.root / ".well-known" / "oauth-authorization-server" / "mcp")
        missing <- get("10.0.0.3", Path.root / "favicon.ico")
        after <- mcp("10.0.0.3", "initialize", initParams)
      // zio-http-mcp answers a GET under its endpoint with its own error (405); heroku-ops has no OAuth to discover
      yield assertTrue(!discovery.status.isSuccess, rootDiscovery.status.code == 404, missing.status.code == 404, isHandshake(after))
    },
    test("without a token /mcp still answers the handshake behind the guard, and the tools still need the token") {
      for
        init <- mcp("10.0.0.4", "initialize", initParams)
        list <- mcp("10.0.0.4", "tools/list")
      yield assertTrue(isHandshake(init), list._1 == 200, list._2.contains("\"code\":-32001"))
    },
    test("drains, webhooks, /alarm and /health are never blocked, even at high volume from one address that a probe flagged") {
      val ip = "10.0.0.5"
      for
        _ <- setup
        probe <- get(ip, Path.root / "wp-admin" / "setup-config.php")
        blocked <- mcp(ip, "initialize", initParams)
        drains <- ZIO.foreach(1 to 300)(_ => drain(ip))
        hooks <- ZIO.foreach(1 to 300)(_ => hook(ip))
        alarms <- ZIO.foreach(1 to 300)(_ => get(ip, Path.root / "alarm"))
        health <- get(ip, Path.root / "health")
        s <- ZIO.serviceWithZIO[Ops](_.state.get)
      yield assertTrue(
        probe.status.code == 404, !isHandshake(blocked),
        drains.forall(_.status.code == 204), hooks.forall(_.status.code == 204), alarms.forall(_.status.code == 200), health.status.code == 200,
        s.stats.drainBatches == 300, s.stats.hooks == 300,
      )
    },
    test("an MCP request's log line carries the request id and the guard's client_ip and guard_tier") {
      for
        _ <- send(from("10.0.0.6", Request.post(URL(Path.root / "mcp"), Body.fromString("""{"jsonrpc":"2.0","id":1,"method":"ping"}"""))
               .addHeader("X-Request-ID", "f9ed4675-f1c5-3513-c61a-3b3b4e25b4c0")))
        out <- ZTestLogger.logOutput
        line = out.filter(_.message().startsWith("mcp http=POST rpc=ping"))
      yield assertTrue(
        line.map(_.annotations.get("request_id")) == Chunk(Some("f9ed4675-f1c5-3513-c61a-3b3b4e25b4c0")),
        line.map(_.annotations.get("client_ip")) == Chunk(Some("10.0.0.6")),
        line.map(_.annotations.get("guard_tier")) == Chunk(Some("Regular")),
      )
    },
  ).provide(layer, Scope.default)
