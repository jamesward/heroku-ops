package herokuops

import com.jamesward.zio_http_guard.guard.Guard
import zio.*
import zio.http.*

object HerokuOps extends ZIOAppDefault:
  /** Drain batches are small, but a busy app can send a few hundred KB at once. */
  private val MaxRequestBytes = 2 * 1024 * 1024

  private val serverConfig: ZLayer[Any, Nothing, Server.Config] = ZLayer.fromZIO:
    System.envOrElse("PORT", "8080").orDie.flatMap: port =>
      ZIO.fromOption(port.toIntOption).orDieWith(_ => IllegalStateException(s"PORT is not a number: $port"))
    .map(Server.Config.default.port(_).disableRequestStreaming(MaxRequestBytes))

  /** Runs `tick` at every `interval`. One that hits a defect is logged, and the next one runs all the same. */
  def loop(name: String, interval: Duration)(tick: UIO[Unit]): URIO[Scope, Unit] =
    Ops.logDefect(name)(tick).schedule(Schedule.fixed(interval)).forkScoped.unit

  private val background: ZIO[Ops & Scope, Nothing, Unit] =
    for
      ops <- ZIO.service[Ops]
      _ <- ops.refreshConfig
      _ <- loop("refreshing the watched apps", 5.minutes)(ops.refreshConfig)
      _ <- loop("probing the apps", 1.minute)(ops.probeAll)
      _ <- loop("evaluating the apps", 30.seconds)(ops.evaluateAll)
      alarmOn <- Ref.make(false)
      _ <- loop("the alarm", 1.second)(ops.alarmTick(alarmOn))
    yield ()

  /** JSON logs (one event per line, `request_id` from the router's `X-Request-ID` on every entry made while a request is handled).
    * Installed as the bootstrap, not with `.provide`, so the fibers the server forks inherit it. */
  override val bootstrap = AppLogging.json

  /** Every route, with the request id on its log entries: `/mcp` and unmatched paths behind the guard, Heroku's drains and webhooks,
    * `/alarm` and `/health` not (see `HerokuOpsGuard`). */
  val app: Routes[Ops & Settings & Guard, Response] =
    (OpsRoutes.routes @@ OpsRoutes.logDefects @@ OpsRoutes.requestId) ++ HerokuOpsGuard(OpsMcp.routes)

  def run =
    (background *> Server.serve(app))
      .provide(Ops.live, Settings.live, HerokuOpsGuard.layer, Client.default, Server.live, serverConfig, Scope.default)
