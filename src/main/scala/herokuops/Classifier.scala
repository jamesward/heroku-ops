package herokuops

import java.time.Instant
import scala.util.hashing.MurmurHash3

/** Heuristics that turn a log line into events. Detection is patterns and counts, not AI. */
object Classifier:
  /** javadocs' jar-fetch bulkhead answers 503 in 0–2 ms when it is full (#28); a request that did work takes longer. */
  val FastMillis = 5

  private val Pair = raw"""(\w+)=("([^"]*)"|\S*)""".r
  private val Crashed = raw"State changed from \w+ to crashed".r.unanchored
  private val Memory = raw"Error (R1[45]) ".r.unanchored
  private val JsonLevel = raw""""level"\s*:\s*"(\w+)"""".r.unanchored
  private val TextError = raw"\b(ERROR|FATAL)\b".r.unanchored
  private val TextLevel = raw"\b(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)\b".r
  private val Path = raw"""path="([^"?]*)\?[^"]*"""".r
  private val Fwd = raw"""fwd="[^"]*"""".r
  private val Millis = raw"(\d+)ms".r
  private val Control = raw"[\p{Cntrl}&&[^\t]]".r
  private val MemoryField = raw"sample#memory_(total|rss|cache|swap|quota)=(\d+(?:\.\d+)?)MB".r
  private val Dyno = raw"[a-z][a-z0-9_]*\.\d{1,4}".r
  private val AppRequestId = raw"""(?:"request_id"\s*:\s*"|\brequest_id=)([^"\s]{1,201})""".r.unanchored
  /** What a Blood native binary writes to stderr when it dies: a trap (`blood trap: bounds_check in …`), an uncaught failure of `main`
    * (`blood failure: <Type>`) or a signal (`blood crash: …`), perhaps followed by lines of bare addresses. Blood has no panic. */
  private val BloodCrash = raw"^\s*blood (?:trap|failure|crash):".r.unanchored

  /** Router errors that mean the app can't serve. The rest (H15 idle connection on a websocket, H18 and H27 a client that
    * left, H25, H31) are routine for apps with websockets or crawlers: json-paste logs hundreds of H15 a month. */
  private val RouterFaults = Set("H11", "H13", "H14", "H17", "H19", "H20", "H21", "H22", "H23", "H99")

  def logfmt(text: String): Map[String, String] =
    Pair.findAllMatchIn(text).map(m => m.group(1) -> Option(m.group(3)).getOrElse(m.group(2))).toMap

  /** Lines are quoted into a report, so cap them, drop control characters and drop query strings. */
  def sample(text: String): String =
    Control.replaceAllIn(Fwd.replaceAllIn(Path.replaceAllIn(text, m => s"""path="${m.group(1)}""""), "fwd=-"), " ").take(300)

  /** An app's line: a JSON one from its chosen fields ([[JsonLine]]), any other from its start. */
  def appSample(text: String): String = sample(JsonLine.sample(text).getOrElse(text))

  def isDyno(proc: String): Boolean = Dyno.matches(proc)

  /** The app's own line from a dyno (`web.1`), kept to put next to a timeout or 5xx (#24). */
  def appLine(m: LogMessage, at: Instant): Option[AppLine] =
    Option.when(m.source == "app" && isDyno(m.proc)):
      AppLine(at, m.proc, requestId(m.text), appSample(m.text), level(m.text))

  private def requestId(text: String): Option[String] = AppRequestId.findFirstMatchIn(text).map(_.group(1)).filter(RequestRef.validId)

  /** A JSON line by its own `level`, a text line by the most severe level word in it; a Blood crash line is FATAL. */
  private def level(text: String): Option[Level] = JsonLevel.findFirstMatchIn(text) match
    case Some(m)                                        => Level.parse(m.group(1))
    case None if BloodCrash.findFirstIn(text).isDefined => Some(Level.Fatal)
    case None                                           => TextLevel.findAllMatchIn(text).flatMap(m => Level.parse(m.group(1))).maxByOption(_.ordinal)

  def classify(m: LogMessage): List[Event] =
    if m.source == "heroku" && m.proc == "router" then router(m.text)
    else if m.source == "heroku" then dyno(m.proc, m.text)
    else if m.source == "app" then app(m.text)
    else Nil

  private def observed(signal: Signal, text: String) = Event.Observed(signal, sample(text))

  private def router(text: String): List[Event] =
    val f = logfmt(text)
    val status = f.get("status").flatMap(_.toIntOption)
    val failure = f.get("at").filter(_ == "error").flatMap(_ => f.get("code")).flatMap:
      case "H10"                 => Some(Signal.Crash)
      case "H12"                 => Some(Signal.Timeout)
      case c if RouterFaults(c)  => Some(Signal.RouterError)
      case _                     => None
    val serverError = status.filter(_ >= 500).map(_ => Signal.ServerError)
    val seen = Option.when(f.contains("method"))(Event.Request).toList
    val client = f.get("fwd").flatMap(_.split(',').headOption).map(_.trim).filter(_.nonEmpty).map(c => Event.From(MurmurHash3.stringHash(c)))
    val answered503 = status.contains(503) && f.get("at").contains("info")
    val id = f.get("request_id").filter(RequestRef.validId)
    val unavailable = Option.when(answered503)(Event.Unavailable(id))
    val fast = Option.when(answered503 && f.get("service").exists:
      case Millis(ms) => ms.toIntOption.exists(_ <= FastMillis)
      case _          => false
    )(Event.FastUnavailable)
    val request = RequestRef(f.get("dyno").filter(isDyno), id, f.get("path").map(_.takeWhile(_ != '?')).map(sample))
    seen ++ client ++ unavailable ++ fast ++ failure.orElse(serverError).map: sig =>
      Event.Observed(sig, sample(text), Option.when(sig == Signal.Timeout || sig == Signal.ServerError)(request))
    .toList

  /** `Process exited with status N` isn't a crash by itself: json-paste exited with 1 on every SIGTERM stop (idling, deploys). Heroku
    * writes `State changed from up to crashed` when a process dies unexpectedly. */
  private def dyno(proc: String, text: String): List[Event] =
    text match
      case Memory("R15")                      => List(observed(Signal.Crash, text))
      case Memory(_)                          => List(observed(Signal.Memory, text))
      case Crashed()                          => List(observed(Signal.Crash, text))
      case _                                  => memory(proc, text).toList

  /** `source=web.1 dyno=… sample#memory_total=505.16MB sample#memory_rss=496.36MB … sample#memory_quota=1024.00MB`, from Heroku Labs
    * `log-runtime-metrics`. A line without all five fields isn't a memory sample. */
  private def memory(proc: String, text: String): Option[Event] =
    val f = MemoryField.findAllMatchIn(text).map(m => m.group(1) -> m.group(2).toDouble).toMap
    for
      dyno <- Option.when(isDyno(proc))(proc)
      total <- f.get("total")
      rss <- f.get("rss")
      cache <- f.get("cache")
      swap <- f.get("swap")
      quota <- f.get("quota")
    yield Event.Measured(dyno, MemorySample(total, rss, cache, swap, quota))

  /** A structured (JSON) line is an error by its own `level` only: a WARN whose cause quotes Postgres' `FATAL: …` isn't one. Plain text lines
    * have no level field, so for them the words ERROR or FATAL count. A JSON line at `FATAL` is its own signal: the app says that
    * something is broken for everyone until a person fixes it (a key that's refused, a service it can't reach), which a quiet app may log
    * only once or twice in five minutes. A text line's FATAL stays an error: Postgres' own `FATAL: …` is quoted in text lines too. A
    * Blood crash line ([[BloodCrash]]) is FATAL too: it has neither word, and it is the one line that says why the dyno crashed.
    *
    * With the line's `request_id`: an ERROR line's, so `apperror` counts a request once (a failed request often logs its cause and then
    * its request line), and a WARN-or-worse line's, so a 503 of the same request isn't taken for "unavailable, retry". */
  private def app(text: String): List[Event] =
    val signal = JsonLevel.findFirstMatchIn(text) match
      case Some(m) if m.group(1).equalsIgnoreCase("FATAL") => Some(Signal.AppFatal)
      case Some(m)                                          => Option.when(m.group(1).equalsIgnoreCase("ERROR"))(Signal.AppError)
      case None if BloodCrash.findFirstIn(text).isDefined   => Some(Signal.AppFatal)
      case None                                             => Option.when(TextError.findFirstIn(text).isDefined)(Signal.AppError)
    val id = requestId(text)
    signal.map(s => Event.Observed(s, appSample(text))).toList ++
      id.filter(_ => signal.contains(Signal.AppError)).map(Event.ErrorRequest(_)) ++
      id.filter(_ => level(text).exists(_.atLeast(Level.Warn))).map(Event.WarnedRequest(_))
