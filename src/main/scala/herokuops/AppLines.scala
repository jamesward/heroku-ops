package herokuops

import java.time.{Duration, Instant}

/** A log line's level: a JSON line's `level` field, or for a text line the most severe of these words in it. */
enum Level(val label: String) derives CanEqual:
  case Trace extends Level("trace")
  case Debug extends Level("debug")
  case Info extends Level("info")
  case Warn extends Level("warn")
  case Error extends Level("error")
  case Fatal extends Level("fatal")

  def atLeast(other: Level): Boolean = ordinal >= other.ordinal

object Level:
  def parse(name: String): Option[Level] = name.toLowerCase match
    case "warning"              => Some(Warn)
    case "critical" | "panic"   => Some(Fatal)
    case n                      => values.find(_.label == n)

/** One of the app's own log lines (not the router's), from a dyno, quoted like a sample. `requestId` is the router's `X-Request-ID` when
  * the app logs it (`request_id`, the Skill's "Production Servers" convention). */
final case class AppLine(at: Instant, dyno: String, requestId: Option[String], line: String, level: Option[Level] = None) derives CanEqual:
  def warning: Boolean = level.exists(_.atLeast(Level.Warn))

/** Which request a router line is about: its `dyno=`, `request_id=` and `path=` (without the query string) fields. */
final case class RequestRef(dyno: Option[String], requestId: Option[String], path: Option[String] = None) derives CanEqual

object RequestRef:
  /** Heroku's `X-Request-ID`: a UUID the router makes, or a client's own of 20 to 200 ASCII letters, digits or `+/=-` (the router
    * replaces any other). At least one letter or digit, so a placeholder such as `-`, which some apps logged for a request without one,
    * can't join unrelated lines under one id. */
  private val ValidId = raw"(?=[+/=-]*[A-Za-z0-9])[A-Za-z0-9+/=-]{20,200}".r

  def validId(id: String): Boolean = ValidId.matches(id)

/** A timeout or 5xx router line, which the app's lines are matched against: by request id, or by dyno and time. */
final case class Anchor(at: Instant, request: RequestRef):
  def dyno: Option[String] = request.dyno
  def requestId: Option[String] = request.requestId
  def path: Option[String] = request.path

/** The app's own lines around its timeouts and 5xx (#24): a router line says a request took 30 s, the app's lines say where the time went.
  * `recent` is the last [[AppLines.Around]] of lines, so a new timeout can pick up the lines logged before it; `kept` are the lines that
  * matched a timeout or 5xx. `log` is the app's last [[AppLines.LogLines]] lines, whatever they say, for `recent_logs`. All are bounded. */
final case class AppLines(recent: Vector[AppLine], kept: Vector[AppLine], log: Vector[AppLine] = Vector.empty):
  /** Adds a batch of the app's lines. `anchors` are the app's timeouts and 5xx; only those within [[AppLines.Around]] of `at` matter. */
  def add(lines: List[AppLine], anchors: List[Anchor], at: Instant): AppLines =
    val near = anchors.filter(a => !a.at.isBefore(at.minus(AppLines.Around)))
    val candidates = recent ++ lines
    val matched = if near.isEmpty then Vector.empty else candidates.filter(l => near.exists(AppLines.matches(_, l)))
    AppLines(
      recent = candidates.filter(l => !l.at.isBefore(at.minus(AppLines.Around))).takeRight(AppLines.RecentLines),
      kept = if matched.isEmpty then kept else (kept ++ matched).distinct.takeRight(AppLines.KeptLines),
      log = (log ++ lines).takeRight(AppLines.LogLines),
    )

  /** The kept lines of one timeout or 5xx, best first: those of the same request, then the dyno's lines at WARN or worse or that mention
    * the request's path, then its other lines; each group nearest to it in time first. Without a `request_id` in the app's lines, most of
    * the dyno's lines are about other requests (projects#86). */
  def ranked(anchor: Anchor): List[AppLine] =
    val (same, other) = kept.filter(AppLines.matches(anchor, _)).partition(AppLines.sameRequest(anchor, _))
    val (related, rest) = other.partition(l => l.warning || anchor.path.exists(p => p.length > 1 && l.line.contains(p)))
    def nearest(ls: Vector[AppLine]) = ls.sortBy(l => Duration.between(anchor.at, l.at).abs)
    (same.sortBy(_.at) ++ nearest(related) ++ nearest(rest)).toList

object AppLines:
  val empty: AppLines = AppLines(Vector.empty, Vector.empty)
  /** A request that times out took 30 s, and the app may log its end after the router gave up on it. */
  val Around: Duration = Duration.ofSeconds(30)
  /** javadocs logs about 150 lines a minute, so this is more than [[Around]] of it. */
  val RecentLines = 400
  val KeptLines = 500
  /** About 13 minutes of javadocs (150 lines a minute) and hours of a quiet app. A line is at most 300 characters, so 20 apps at most
    * about 30 MB. */
  val LogLines = 2000

  def sameRequest(a: Anchor, l: AppLine): Boolean = a.requestId.isDefined && a.requestId == l.requestId

  def matches(a: Anchor, l: AppLine): Boolean =
    sameRequest(a, l) ||
      (a.dyno.contains(l.dyno) && !l.at.isBefore(a.at.minus(Around)) && !l.at.isAfter(a.at.plus(Around)))
