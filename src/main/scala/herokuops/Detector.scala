package herokuops

import java.time.{Duration, Instant}

/** Rolling per-app counters, in per-minute buckets, and the rules that turn them into an alert. Pure: the caller owns the state. */
final case class Bucket(
    requests: Int,
    counts: Map[Signal, Int],
    samples: Map[Signal, List[String]],
    memory: Option[MemoryPeak] = None,
    /** 503s answered within [[Classifier.FastMillis]]. */
    fastUnavailable: Int = 0,
    /** 503s the app answered (the router's `at=info`), however long they took. */
    unavailable: Int = 0,
    /** Requests per client hash, at most [[Detector.MaxClients]] clients. */
    clients: Map[Int, Int] = Map.empty,
    /** The `request_id`s of the app's ERROR lines (at most [[Detector.MaxIds]]), and how many of the minute's ERROR lines they cover: `apperror`
      * counts each request once. */
    errorRequests: Set[String] = Set.empty,
    errorLinesWithId: Int = 0,
    /** The `request_id`s of the app's lines at WARN or worse, and of the 503s it answered (each at most [[Detector.MaxIds]]). */
    warnedRequests: Set[String] = Set.empty,
    unavailableRequests: Set[String] = Set.empty,
)

final case class AppState(
    buckets: Map[Long, Bucket],
    probeFailures: Int,
    probeSuccesses: Int,
    down: Boolean,
    active: Set[Signal],
    lastFire: Map[Signal, Instant],
    /** When the last crash line was counted, so the lines of one crash count once (see [[Detector.CrashLines]]). */
    lastCrash: Option[Instant] = None,
    /** Webhook `dyno crashed` reports not yet counted, held for [[Detector.ReleaseRestart]] in case a release explains them. */
    heldDynoCrashes: List[Instant] = Nil,
    lastRelease: Option[Instant] = None,
    lastMemory: Option[MemoryReading] = None,
    /** When each condition was last found, alerted or held: an onset alerts again only after [[Detector.Cooldown]] without it. */
    lastSeen: Map[Signal, Instant] = Map.empty,
)

/** A `servererror` whose 5xx are nearly all 503s answered by the app: its deliberate "unavailable, retry" answer (javadocs' bulkhead, #28,
  * and its 20 s wait for a busy parse, projects#86), not a failure. It alerts only once it lasts the whole window (`sustained`). `burst`
  * when they are also fast 503s while the request rate is a multiple of its baseline: the app shedding a burst. */
final case class Shedding(sustained: Boolean, burst: Option[Burst]) derives CanEqual

/** `factor` is the busiest minute of the window over the baseline. `clients` and `busiest` describe the window's requests: how many
  * clients, and how many requests the busiest one sent. */
final case class Burst(factor: Double, clients: Int, busiest: Option[Int]) derives CanEqual

final case class Reason(signal: Signal, count: Int, shedding: Option[Shedding] = None) derives CanEqual:
  def text: String =
    val base = s"${signal.toString.toLowerCase} x$count"
    shedding.fold(base): sh =>
      val held = if sh.sustained then "" else s"; not alerted unless it lasts ${Detector.WindowMinutes} minutes"
      sh.burst match
        case Some(b) =>
          val share = b.busiest.fold("no client addresses"): n =>
            s"${b.clients}${if b.clients >= Detector.MaxClients then "+" else ""} clients, the busiest sent $n requests"
          f"$base (fast 503s during a ${b.factor}%.0f× request burst; $share$held)"
        case None => s"""$base (503s from the app, its "unavailable, retry" answer$held)"""

final case class Alert(app: AppName, at: Instant, reasons: List[Reason], samples: List[String])

object Detector:
  val WindowMinutes = 5
  val KeepMinutes = 60
  /** A condition that comes back alerts again only after it was quiet (not found) this long, so a flapping one doesn't fire repeatedly. */
  val Cooldown: Duration = Duration.ofMinutes(30)
  /** A condition that never clears (javadocs has been over its memory quota for hours) alerts again only after this long. */
  val Repeat: Duration = Duration.ofHours(24)
  /** One crash writes several lines within a second (R15, `State changed from up to crashed`, the webhook's `dyno crashed`): lines this
    * close together count as one crash, and all of them are kept as samples. */
  val CrashLines: Duration = Duration.ofSeconds(10)
  /** A release restarts the dynos, and the dyno webhook reports that as `crashed` 1–2 s before or after the release webhook (javadocs v244
    * and v247). A webhook-only `dyno crashed` this close to a release isn't a crash. */
  val ReleaseRestart: Duration = Duration.ofSeconds(30)
  val DownAfterFailures = 3
  val UpAfterSuccesses = 2

  /** How many of a signal in the window raise an alert. */
  private val Thresholds: Map[Signal, Int] = Map(
    Signal.Crash -> 1, Signal.ReleaseFailed -> 1, Signal.BuildFailed -> 1,
    Signal.Memory -> 3, Signal.Timeout -> 5, Signal.RouterError -> 5, Signal.AppError -> 10, Signal.AppFatal -> 1,
  )
  /** 5xx are rare in practice (none in hours of webjars, file-service, javadocs and semver traffic), so a few are news. */
  val ServerErrorMinimum = 5
  val ServerErrorRatio = 0.01
  /** Held: at least this share of the window's 5xx are 503s answered by the app. A burst: as many are fast 503s, the busiest minute has
    * this many times the baseline's requests per minute, and the baseline is the minutes before the window, at least [[BaselineMinutes]]
    * of them with data. */
  val SheddingShare = 0.9
  val BurstFactor = 3.0
  val BaselineMinutes = 10
  /** Distinct clients counted per minute; beyond it a minute's count reads as "at least". */
  val MaxClients = 500
  /** Distinct request ids kept per minute, of each kind; an ERROR line past it counts as a line of its own. */
  val MaxIds = 500
  /** Not held: at least this share of the window's app-answered 503s (those with a `request_id`) have an app line at WARN or worse of the
    * same request. The app says those requests failed (a database that is down: rpms logs `Request failed` and answers 503), while javadocs'
    * busy answers log at INFO. */
  val FailingShare = 0.5

  def threshold(signal: Signal): Int = Thresholds(signal)

  val empty: AppState = AppState(Map.empty, 0, 0, false, Set.empty, Map.empty)

  private def minute(at: Instant): Long = at.getEpochSecond / 60

  private val noBucket = Bucket(0, Map.empty, Map.empty)

  def record(s: AppState, event: Event, at: Instant): AppState =
    val m = minute(at)
    val b = s.buckets.getOrElse(m, noBucket)
    val updated = event match
      case Event.Request => b.copy(requests = b.requests + 1)
      case Event.FastUnavailable => b.copy(fastUnavailable = b.fastUnavailable + 1)
      case Event.Unavailable(id) => b.copy(unavailable = b.unavailable + 1, unavailableRequests = add(b.unavailableRequests, id))
      case Event.ErrorRequest(id) =>
        if b.errorRequests.contains(id) || b.errorRequests.size < MaxIds then
          b.copy(errorRequests = b.errorRequests + id, errorLinesWithId = b.errorLinesWithId + 1)
        else b
      case Event.WarnedRequest(id) => b.copy(warnedRequests = add(b.warnedRequests, Some(id)))
      case Event.From(c) =>
        if b.clients.contains(c) || b.clients.size < MaxClients then b.copy(clients = b.clients.updated(c, b.clients.getOrElse(c, 0) + 1)) else b
      case Event.Measured(_, memory) => b.copy(memory = Some(b.memory.fold(MemoryPeak.of(memory))(_.max(memory))))
      case Event.Observed(sig, sample, _) =>
        val sameCrash = sig == Signal.Crash && s.lastCrash.exists(near(_, at, CrashLines))
        b.copy(
          counts = if sameCrash then b.counts else b.counts.updated(sig, b.counts.getOrElse(sig, 0) + 1),
          samples = b.samples.updated(sig, (sample :: b.samples.getOrElse(sig, Nil)).take(3)),
        )
    val crashed = event match
      case Event.Observed(Signal.Crash, _, _) => Some(s.lastCrash.filter(_.isAfter(at)).getOrElse(at))
      case _                               => s.lastCrash
    val measured = event match
      case Event.Measured(dyno, memory) if s.lastMemory.forall(!_.at.isAfter(at)) => Some(MemoryReading(at, dyno, memory))
      case _                                                                       => s.lastMemory
    s.copy(buckets = (s.buckets.updated(m, updated)).filter((k, _) => k > m - KeepMinutes), lastCrash = crashed, lastMemory = measured)

  private def add(ids: Set[String], id: Option[String]): Set[String] = id.filter(_ => ids.size < MaxIds).fold(ids)(ids + _)

  private def near(a: Instant, b: Instant, within: Duration): Boolean =
    !a.isBefore(b.minus(within)) && !a.isAfter(b.plus(within))

  /** A dyno webhook said `crashed`. Dropped when a release came within [[ReleaseRestart]] before it; otherwise held until [[settle]]. */
  def dynoCrashed(s: AppState, at: Instant): AppState =
    if s.lastRelease.exists(near(_, at, ReleaseRestart)) then s
    else s.copy(heldDynoCrashes = at :: s.heldDynoCrashes)

  /** A release succeeded: held dyno crashes within [[ReleaseRestart]] of it were its restart, not crashes. */
  def released(s: AppState, at: Instant): AppState =
    s.copy(lastRelease = Some(at), heldDynoCrashes = s.heldDynoCrashes.filterNot(near(_, at, ReleaseRestart)))

  val DynoCrashedSample = "dyno crashed (webhook)"

  /** Counts the held dyno crashes that no release explained within [[ReleaseRestart]], at the time they were reported. Returns their times,
    * for the recent events. */
  def settle(s: AppState, at: Instant): (AppState, List[Instant]) =
    val (due, held) = s.heldDynoCrashes.partition(t => !t.isAfter(at.minus(ReleaseRestart)))
    val counted = due.sorted.foldLeft(s.copy(heldDynoCrashes = held))((st, t) => record(st, Event.Observed(Signal.Crash, DynoCrashedSample), t))
    (counted, due.sorted)

  def probe(s: AppState, ok: Boolean): AppState =
    if ok then
      val successes = s.probeSuccesses + 1
      s.copy(probeFailures = 0, probeSuccesses = successes, down = s.down && successes < UpAfterSuccesses)
    else
      val failures = s.probeFailures + 1
      s.copy(probeFailures = failures, probeSuccesses = 0, down = s.down || failures >= DownAfterFailures)

  /** The window's buckets, newest first. */
  private def window(s: AppState, at: Instant): List[Bucket] =
    val m = minute(at)
    s.buckets.toList.collect { case (k, b) if k > m - WindowMinutes && k <= m => k -> b }.sortBy(-_._1).map(_._2)

  /** What is wrong right now, whether or not it has alerted. */
  def conditions(s: AppState, at: Instant): List[Reason] = reasons(s, at)

  def minuteOf(at: Instant): Long = minute(at)

  private def reasons(s: AppState, at: Instant): List[Reason] =
    val w = window(s, at)
    def lines(sig: Signal) = w.map(_.counts.getOrElse(sig, 0)).sum
    // An ERROR line with a request_id counts once per request in the window: a failed request often logs its cause, then its request line.
    def total(sig: Signal) =
      if sig == Signal.AppError then lines(sig) - w.map(_.errorLinesWithId).sum + w.flatMap(_.errorRequests).toSet.size
      else lines(sig)
    val counted = Thresholds.toList.collect { case (sig, min) if total(sig) >= min => Reason(sig, total(sig)) }
    val requests = w.map(_.requests).sum
    val errors = total(Signal.ServerError)
    val server = Option.when(errors >= ServerErrorMinimum && errors.toDouble / requests.max(1) >= ServerErrorRatio):
      Reason(Signal.ServerError, errors, shedding(s, at, errors))
    val probe = Option.when(s.down)(Reason(Signal.ProbeDown, s.probeFailures))
    counted ++ server ++ probe

  private def shedding(s: AppState, at: Instant, errors: Int): Option[Shedding] =
    val m = minute(at)
    val w = (m - WindowMinutes + 1 to m).map(k => s.buckets.getOrElse(k, noBucket))
    val answered = w.flatMap(_.unavailableRequests).toSet
    val warned = w.flatMap(_.warnedRequests).toSet
    val failing = answered.nonEmpty && answered.count(warned) >= answered.size * FailingShare
    Option.when(!failing && w.map(_.unavailable).sum >= errors * SheddingShare):
      Shedding(w.forall(_.counts.getOrElse(Signal.ServerError, 0) > 0), burst(s, m, w, errors))

  private def burst(s: AppState, m: Long, w: Seq[Bucket], errors: Int): Option[Burst] =
    val baseline = s.buckets.collect { case (k, b) if k <= m - WindowMinutes => b.requests }.toList
    val fast = w.map(_.fastUnavailable).sum
    val peak = w.map(_.requests).max
    Option.when(baseline.size >= BaselineMinutes && fast >= errors * SheddingShare):
      peak / (baseline.sum.toDouble / baseline.size).max(1)
    .filter(_ >= BurstFactor).map: factor =>
      val clients = w.flatMap(_.clients).groupMapReduce(_._1)(_._2)(_ + _)
      Burst(factor, clients.size, clients.values.maxOption)

  /** An alert for each condition that has just started after [[Cooldown]] without it (or for the first time), or that last alerted
    * [[Repeat]] ago. A condition that flaps (the window dips under its threshold for a minute) alerts once, then again after [[Repeat]]. */
  def evaluate(app: AppName, s: AppState, at: Instant): (AppState, Option[Alert]) =
    val all = reasons(s, at)
    // A held servererror that hasn't lasted the window is neither alerted nor active, so it alerts as a new condition once it has. It
    // still counts as seen: the condition hasn't gone quiet.
    val found = all.filterNot(_.shedding.exists(!_.sustained))
    val due = found.filter: r =>
      val onset = !s.active.contains(r.signal)
      val quiet = s.lastSeen.get(r.signal).forall(!_.isAfter(at.minus(Cooldown)))
      s.lastFire.get(r.signal).forall(l => (onset && quiet) || !l.isAfter(at.minus(Repeat)))
    val next = s.copy(
      active = found.map(_.signal).toSet,
      lastFire = s.lastFire ++ due.map(_.signal -> at),
      lastSeen = s.lastSeen ++ all.map(_.signal -> at),
    )
    if due.isEmpty then (next, None)
    else
      // The alerted conditions' samples first, an app's FATAL line (a Blood crash's trap) before all: it says why.
      val first = due.map(_.signal).sortBy(sig => if sig == Signal.AppFatal then -1 else sig.ordinal)
      val w = window(s, at)
      val samples = (first ++ Signal.values.filterNot(first.contains)).flatMap(sig => w.flatMap(_.samples.getOrElse(sig, Nil))).distinct.take(5)
      (next, Some(Alert(app, at, due, samples)))
