package herokuops

import zio.schema.{Schema, derived}

import java.time.Instant

final case class ProbeOut(at: Instant, ok: Boolean, status: Option[Int], millis: Long) derives Schema
final case class ReleaseOut(version: Int, at: Instant, description: String) derives Schema
/** `rssSwapMb` is what Heroku's R14 compares with `quotaMb`; `totalMb` also counts reclaimable page cache (#25). */
final case class MemoryOut(rssSwapMb: Double, quotaMb: Double, rssMb: Double, swapMb: Double, cacheMb: Double, totalMb: Double) derives Schema, CanEqual
final case class MemoryReadingOut(at: Instant, dyno: String, memory: MemoryOut) derives Schema, CanEqual
final case class AppSummary(
    app: String,
    repo: String,
    url: String,
    status: String,
    logsSecondsAgo: Option[Long],
    probe: Option[ProbeOut],
    conditions: List[String],
    lastRelease: Option[ReleaseOut],
    routineConfigured: Boolean,
    memory: Option[MemoryReadingOut],
) derives Schema
/** How many clients (the router's `fwd`) sent the minute's requests, and how many the busiest one sent. `capped` when there were more than
  * `distinct` (#28). Addresses are never kept or returned, only counts. */
final case class ClientsOut(distinct: Int, busiest: Int, capped: Boolean) derives Schema, CanEqual
/** `memory` is the minute's peak of each field, across samples and dynos, when the app logs `log-runtime-metrics`. `signals` also has
  * `app503`, the 503s the app answered itself (not a router H-code), and `fast503`, those answered within 5 ms (shedding, not failing). */
final case class MinutePoint(minute: Instant, requests: Int, signals: Map[String, Int], memory: Option[MemoryOut], clients: Option[ClientsOut] = None) derives Schema
final case class AppDetail(summary: AppSummary, lastMinutes: List[MinutePoint]) derives Schema
final case class Apps(apps: List[AppSummary]) derives Schema
final case class Series(app: String, points: List[MinutePoint]) derives Schema
/** One of the app's own lines near a timeout or 5xx; `sameRequest` when it carries the router line's request id (#24). */
final case class AppLineOut(at: Instant, dyno: String, sameRequest: Boolean, line: String) derives Schema, CanEqual
/** `appLines` only when asked for, and only for a timeout or 5xx. `buildOutput`: for the app's latest buildfailed, the end of its output. */
final case class EventOut(at: Instant, signal: String, sample: String, appLines: Option[List[AppLineOut]] = None, buildOutput: Option[List[String]] = None) derives Schema
/** `note` says when app lines were left out to keep the response small (see [[Triage.AppLinesBudget]]). */
final case class Events(app: String, events: List[EventOut], note: Option[String] = None) derives Schema
/** One of the app's own lines, for `recent_logs`. */
final case class LogLineOut(at: Instant, dyno: String, level: Option[String], requestId: Option[String], line: String) derives Schema, CanEqual
/** `matched` counts every kept line that passed the filter, `lines` the newest of them that fit, oldest first. `keptSince` is the oldest
  * line heroku-ops still has for the app (it keeps the last [[AppLines.LogLines]], in memory). */
final case class Logs(app: String, lines: List[LogLineOut], matched: Int, keptSince: Option[Instant], note: Option[String] = None) derives Schema, CanEqual
final case class AddedOut(at: Instant, conditions: List[String]) derives Schema
final case class IncidentOut(
    id: String,
    at: Instant,
    app: String,
    conditions: List[String],
    samples: List[String],
    delivery: String,
    added: List[AddedOut],
) derives Schema
final case class Incidents(incidents: List[IncidentOut]) derives Schema
/** `historySince` is when heroku-ops started: releases are kept in memory, so an empty list means none seen since then. */
final case class Releases(app: String, releases: List[ReleaseOut], historySince: Instant) derives Schema

/** Read-only views of what heroku-ops knows, for the MCP tools. Pure: state and the time in, data out. */
object Triage:
  def find(s: OpsState, app: String): Either[String, Watched] =
    AppName.parse(app).toOption.flatMap(a => s.watched.get(a)).toRight:
      s"unknown app '$app'; watched apps: ${s.watched.keys.map(_.value).toList.sorted.mkString(", ")}"

  private def describe(r: Reason) = r.text

  private def release(r: Release) = ReleaseOut(r.version, r.at, r.description)

  private def memory(m: MemorySample, rssSwap: Double) = MemoryOut(rssSwap, m.quota, m.rss, m.swap, m.cache, m.total)

  def summary(s: OpsState, w: Watched, now: Instant): AppSummary =
    val st = s.app(w.app)
    val conditions = Detector.conditions(st, now)
    val status =
      if st.down then "down"
      else if conditions.nonEmpty then "degraded"
      else if s.lastLog.contains(w.app) || s.lastProbe.contains(w.app) then "ok"
      else "no-data"
    AppSummary(
      w.app.value, w.repo, w.url, status,
      s.lastLog.get(w.app).map(at => now.getEpochSecond - at.getEpochSecond),
      s.lastProbe.get(w.app).map(p => ProbeOut(p.at, p.ok, p.status, p.millis)),
      conditions.map(describe),
      s.releases.get(w.app).flatMap(_.headOption).map(release),
      w.routine.isDefined,
      st.lastMemory.map(m => MemoryReadingOut(m.at, m.dyno, memory(m.sample, m.sample.rssSwap))),
    )

  def apps(s: OpsState, now: Instant): Apps = Apps(s.watched.values.toList.sortBy(_.app.value).map(summary(s, _, now)))

  def series(s: OpsState, w: Watched, now: Instant, minutes: Int): List[MinutePoint] =
    val st = s.app(w.app)
    val current = Detector.minuteOf(now)
    ((current - minutes + 1) to current).toList.map: m =>
      val b = st.buckets.get(m)
      MinutePoint(Instant.ofEpochSecond(m * 60), b.map(_.requests).getOrElse(0),
        b.map(x => x.counts.collect { case (sig, n) if n > 0 => sig.toString.toLowerCase -> n } ++
          Option.when(x.unavailable > 0)("app503" -> x.unavailable) ++ Option.when(x.fastUnavailable > 0)("fast503" -> x.fastUnavailable)).getOrElse(Map.empty),
        b.flatMap(_.memory).map(p => memory(p.fields, p.rssSwap)),
        b.flatMap(x => x.clients.values.maxOption.map(ClientsOut(x.clients.size, _, x.clients.size >= Detector.MaxClients))))

  def detail(s: OpsState, w: Watched, now: Instant): AppDetail = AppDetail(summary(s, w, now), series(s, w, now, 15))

  val AppLinesPerEvent = 20
  /** The app lines of one response, in characters (each line's text plus [[AppLineOverhead]]): 10 events of 20 lines came to 51 KB, over
    * an agent's tool-output limit (projects#86). */
  val AppLinesBudget = 20000
  /** About what the JSON of a line's `at`, `dyno` and `sameRequest` adds to its text. */
  private val AppLineOverhead = 80

  /** The app lines given out so far in one response, and how many were left out for the budget. */
  private final case class Given(shown: Set[AppLine], chars: Int, dropped: Int)

  /** With `appLines`, a timeout or 5xx also has the app's own lines (see [[AppLines.ranked]]): at most [[AppLinesPerEvent]] each, none
    * already given for a newer event, and at most [[AppLinesBudget]] in all. */
  def events(s: OpsState, w: Watched, signal: Option[String], limit: Int, appLines: Boolean = false): Events =
    val all = s.recent.getOrElse(w.app, Vector.empty).reverse
    val picked = signal.fold(all)(sig => all.filter(_.signal.toString.equalsIgnoreCase(sig)))
    val lines = s.appLines.getOrElse(w.app, AppLines.empty)
    def cost(l: AppLine) = l.line.length + AppLineOverhead
    def context(n: Notable, g: Given): (Option[List[AppLineOut]], Given) =
      Option.when(appLines)(n.anchor).flatten.fold((None, g)): a =>
        val fresh = lines.ranked(a).filterNot(g.shown).take(AppLinesPerEvent)
        val fits = fresh.scanLeft(g.chars)(_ + cost(_)).tail.takeWhile(_ <= AppLinesBudget).size
        val (kept, over) = fresh.splitAt(fits)
        val out = kept.sortBy(_.at).map(l => AppLineOut(l.at, l.dyno, AppLines.sameRequest(a, l), l.line))
        (Some(out), Given(g.shown ++ kept, g.chars + kept.map(cost).sum, g.dropped + over.size))
    def output(n: Notable) = s.builds.get(w.app).filter(b => n.signal == Signal.BuildFailed && b.at.equals(n.at) && b.lines.nonEmpty).map(_.lines)
    val (out, total) = picked.take(limit).toList.foldLeft((List.empty[EventOut], Given(Set.empty, 0, 0))):
      case ((acc, g), n) =>
        val (ctx, next) = context(n, g)
        (EventOut(n.at, n.signal.toString.toLowerCase, n.sample, ctx, output(n)) :: acc, next)
    val note = Option.when(total.dropped > 0):
      s"${total.dropped} app lines left out to keep this response under about $AppLinesBudget characters of them; ask for fewer events (limit) or one signal to see them"
    Events(w.app.value, out.reverse, note)

  /** The characters of one `recent_logs` response, counted as for [[AppLinesBudget]]. */
  val LogsBudget = 20000

  /** The app's newest kept lines that match `filter` and are at most `minutes` old: at most `limit`, and at most [[LogsBudget]]. */
  def logs(s: OpsState, w: Watched, filter: Option[LogFilter], minutes: Option[Int], limit: Int, now: Instant): Logs =
    val log = s.appLines.getOrElse(w.app, AppLines.empty).log
    val recent = minutes.fold(log)(m => log.filter(!_.at.isBefore(now.minusSeconds(m * 60L))))
    val matched = filter.fold(recent)(f => recent.filter(f.matches))
    val newest = matched.takeRight(limit).reverse
    val fits = newest.scanLeft(0)(_ + _.line.length + AppLineOverhead).tail.takeWhile(_ <= LogsBudget).size
    val shown = newest.take(fits).reverse
    val left = matched.size - shown.size
    val note = Option.when(left > 0):
      s"$left older matching lines left out (limit $limit, or about $LogsBudget characters); narrow the filter or minutes, or raise limit"
    Logs(w.app.value, shown.toList.map(l => LogLineOut(l.at, l.dyno, l.level.map(_.label), l.requestId, l.line)), matched.size, log.headOption.map(_.at), note)

  def incidents(s: OpsState, app: Option[String], limit: Int): Incidents =
    val all = s.incidents.reverse.filter(i => app.forall(_.equalsIgnoreCase(i.app.value)))
    Incidents(all.take(limit).toList.map: i =>
      IncidentOut(i.id, i.at, i.app.value, i.reasons.map(describe), i.samples, i.delivery match
        case Delivery.Fired(session)    => s"fired the routine: $session"
        case Delivery.Undelivered(why)  => s"not delivered: $why"
      , i.added.map((at, rs) => AddedOut(at, rs.map(describe)))))

  def releases(s: OpsState, w: Watched): Releases = Releases(w.app.value, s.releases.getOrElse(w.app, Nil).map(release), s.since)
