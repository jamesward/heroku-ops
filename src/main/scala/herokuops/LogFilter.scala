package herokuops

import scala.annotation.tailrec

/** Which of an app's lines `recent_logs` returns, parsed from a filter expression such as
  * `level:warn dyno:web (timeout OR "pool exhausted") -healthcheck`:
  *
  *   - a word or a `"quoted phrase"` matches lines that contain it, ignoring case;
  *   - `level:warn` matches WARN or worse (levels: trace, debug, info, warn, error, fatal); a line without a level has none;
  *   - `dyno:web.1` matches that dyno, `dyno:web` every `web` dyno;
  *   - `request_id:<id>` matches the lines that carry the router's `X-Request-ID`;
  *   - terms next to each other must all match (`AND` may be written), `OR` matches either, `NOT` or `-` negates, parentheses group.
  *
  * Keywords are case-insensitive; quote them to search for the word. The text matched is the line as heroku-ops keeps it (the chosen
  * fields of a JSON line, [[JsonLine]]), not the raw line. */
enum LogFilter derives CanEqual:
  case Text(text: String)
  case AtLeast(level: Level)
  case Dyno(name: String)
  case Request(id: String)
  case Not(filter: LogFilter)
  case And(left: LogFilter, right: LogFilter)
  case Or(left: LogFilter, right: LogFilter)

  def matches(l: AppLine): Boolean = this match
    case Text(t)     => l.line.toLowerCase.contains(t.toLowerCase)
    case AtLeast(lv) => l.level.exists(_.atLeast(lv))
    case Dyno(d)     => if d.contains('.') then l.dyno == d else l.dyno.startsWith(s"$d.")
    case Request(id) => l.requestId.contains(id)
    case Not(f)      => !f.matches(l)
    case And(a, b)   => a.matches(l) && b.matches(l)
    case Or(a, b)    => a.matches(l) || b.matches(l)

object LogFilter:
  val MaxLength = 500

  private enum Token derives CanEqual:
    case Open, Close, Minus
    case Word(text: String, quoted: Boolean)
    case Field(key: String, value: String)

  /** `None` for an empty expression: every line. */
  def parse(expression: String): Either[String, Option[LogFilter]] =
    if expression.length > MaxLength then Left(s"the filter is longer than $MaxLength characters")
    else
      tokens(expression).flatMap: ts =>
        if ts.isEmpty then Right(None)
        else
          disjunction(ts).flatMap:
            case (f, Nil)  => Right(Some(f))
            case (_, rest) => Left(s"unexpected ${show(rest.head)}")

  private def show(t: Token): String = t match
    case Token.Open           => "'('"
    case Token.Close          => "')' without its '('"
    case Token.Minus          => "'-'"
    case Token.Word(w, _)     => s"'$w'"
    case Token.Field(k, v)    => s"'$k:$v'"

  private val Delimiters = Set('(', ')', '"')

  private def tokens(s: String): Either[String, List[Token]] =
    @tailrec def go(i: Int, acc: List[Token]): Either[String, List[Token]] =
      if i >= s.length then Right(acc.reverse)
      else
        val c = s.charAt(i)
        if c.isWhitespace then go(i + 1, acc)
        else if c == '(' then go(i + 1, Token.Open :: acc)
        else if c == ')' then go(i + 1, Token.Close :: acc)
        else if c == '-' && i + 1 < s.length && !s.charAt(i + 1).isWhitespace && s.charAt(i + 1) != ')' then go(i + 1, Token.Minus :: acc)
        else if c == '"' then
          quoted(s, i + 1) match
            case Left(e)           => Left(e)
            case Right((text, at)) => go(at, Token.Word(text, quoted = true) :: acc)
        else
          val end = s.indexWhere(ch => ch.isWhitespace || Delimiters(ch), i) match
            case -1 => s.length
            case n  => n
          val word = s.substring(i, end)
          word.indexOf(':') match
            case -1 => go(end, Token.Word(word, quoted = false) :: acc)
            case colon =>
              val key = word.substring(0, colon)
              val rest = word.substring(colon + 1)
              if rest.isEmpty && end < s.length && s.charAt(end) == '"' then
                quoted(s, end + 1) match
                  case Left(e)            => Left(e)
                  case Right((value, at)) => go(at, Token.Field(key, value) :: acc)
              else go(end, Token.Field(key, rest) :: acc)
    go(0, Nil)

  /** A quoted phrase from `from` (after its `"`), with `\"` and `\\` escapes: its text and where it ends. */
  private def quoted(s: String, from: Int): Either[String, (String, Int)] =
    @tailrec def go(i: Int, acc: String): Either[String, (String, Int)] =
      if i >= s.length then Left("a quoted phrase has no closing '\"'")
      else
        s.charAt(i) match
          case '"'                      => Right((acc, i + 1))
          case '\\' if i + 1 < s.length => go(i + 2, acc + s.charAt(i + 1))
          case ch                       => go(i + 1, acc + ch)
    go(from, "")

  private type Parsed = Either[String, (LogFilter, List[Token])]

  private def keyword(t: Token, k: String): Boolean = t match
    case Token.Word(w, false) => w.equalsIgnoreCase(k)
    case _                    => false

  private def disjunction(ts: List[Token]): Parsed =
    conjunction(ts).flatMap: (left, rest) =>
      rest match
        case or :: more if keyword(or, "OR") => disjunction(more).map((right, after) => (LogFilter.Or(left, right), after))
        case _                               => Right((left, rest))

  private def conjunction(ts: List[Token]): Parsed =
    unary(ts).flatMap: (left, rest) =>
      rest match
        case and :: more if keyword(and, "AND")                                    => conjunction(more).map((r, after) => (LogFilter.And(left, r), after))
        case next :: _ if next != Token.Close && !keyword(next, "OR")              => conjunction(rest).map((r, after) => (LogFilter.And(left, r), after))
        case _                                                                     => Right((left, rest))

  private def unary(ts: List[Token]): Parsed = ts match
    case Nil                                     => Left("the filter ends where a term was expected")
    case Token.Minus :: rest                     => unary(rest).map((f, after) => (LogFilter.Not(f), after))
    case not :: rest if keyword(not, "NOT")      => unary(rest).map((f, after) => (LogFilter.Not(f), after))
    case t :: _ if keyword(t, "AND") || keyword(t, "OR") => Left(s"${show(t)} needs a term before it; quote it to search for the word")
    case Token.Open :: rest =>
      disjunction(rest).flatMap:
        case (f, Token.Close :: after) => Right((f, after))
        case _                         => Left("a '(' has no closing ')'")
    case Token.Close :: _                        => Left(show(Token.Close))
    case Token.Word(w, _) :: rest                => Right((LogFilter.Text(w), rest))
    case Token.Field(k, v) :: rest               => field(k, v).map((_, rest))

  private def field(key: String, value: String): Either[String, LogFilter] =
    if value.isEmpty then Left(s"'$key:' has no value")
    else
      key.toLowerCase match
        case "level"      => Level.parse(value).map(LogFilter.AtLeast(_)).toRight(s"unknown level '$value'; levels: ${Level.values.map(_.label).mkString(", ")}")
        case "dyno"       => Right(LogFilter.Dyno(value))
        case "request_id" => Right(LogFilter.Request(value))
        case _            => Left(s"unknown field '$key' (fields: level, dyno, request_id); quote text that has a ':' to search for it")
