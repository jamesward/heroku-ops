# AGENTS.md: heroku-ops

heroku-ops watches the factory's production Heroku apps. Each app sends it logs (a log drain), Heroku webhooks and a URL probe. It detects incidents with heuristics (no AI) and fires the app's existing `<repo> maintenance` routine through its API trigger, with a short text payload; the routine opens the incident issue and may propose a fix. heroku-ops holds no GitHub or Heroku-write credentials. Its design and rules are in [DESIGN.md](https://github.com/jamesward/projects/blob/main/DESIGN.md) (principles 1, 6, 7, 9, 10, 12 and 13) and the plan is in the heroku-ops section of [TODO.md](https://github.com/jamesward/projects/blob/main/TODO.md), both in `jamesward/projects`. 

## What it does now

- `POST /drain?app=<app>` receives a Heroku HTTPS log drain (octet-counted syslog frames), checked with Basic auth `drain:<secret>`.
- `POST /hook?app=<app>` receives app webhooks (release, build, dyno), checked with the `Heroku-Webhook-Hmac-SHA256` signature.
- A failed build's webhook carries the commit (`source_blob.version`) and `output_stream_url`, a signed URL that needs no Heroku credential. heroku-ops reads the end of that stream (`BuildOutput`: only HTTPS on `build-output.heroku.com`, at most 20 s, the last 64 KB, then the last 50 lines and 4,000 characters, each quoted like a log sample) before it records the `buildfailed` event, and puts the lines in the fire text and in `recent_events` (`buildOutput`, the app's latest failed build only). Without it the routine saw only `build failed` (projects#68). The URL is never logged or kept.
- The secrets are HMACs of `OPS_SECRET` per app and kind (`Secrets`), the same derivation as `factory-heroku.py` in the factory repo.
- `GET /health` reports counters and heap use as JSON, always 200. Its `status` is `degraded` and `undelivered` lists the incidents of the last 24 hours that could not be handed to their app's routine (no fire token, 429, a paused routine).
- **The alarm** is the fallback channel for those incidents, the one alert that doesn't go through a routine (`Alarm.scala`). While an undelivered incident is less than 30 minutes old, heroku-ops requests its own public `GET /alarm` once a second (`Ops.alarmTick`; the address is the `Host` and `X-Forwarded-Proto` of the first request the app received, kept by the `learnOwnUrl` middleware, so there is no setting for it) and `/alarm` answers 503. The Heroku router counts those as failed requests of `jw-heroku-ops`, so a threshold alert on the app (Heroku dashboard, Metrics, Threshold Alerting; needs a Standard or Performance dyno) emails the owner. The alert is set up by hand: failed requests above a few percent, sensitivity High. One request a second is about 60 a minute; with the drains and webhooks of the watched apps that is a large share of the traffic, so the alert's threshold should stay low. `/alarm` logs one line when it switches on and one when it switches off.
- `POST /mcp` is an MCP server (zio-http-mcp, stateless Streamable HTTP) for triage by maintenance routines and by the owner. Read-only: it changes nothing in heroku-ops or Heroku. Auth is `Authorization: Bearer <token>` where the token is an HMAC of `OPS_SECRET` (`Secrets.mcpToken`); `./factory-heroku.py --mcp-token` in the factory repo prints it, so the master secret never leaves its two homes. Without the token the handshake (`initialize`, `ping`, `server/discover`) is answered normally, so claude.ai's connector check sees a regular server (javadocs.dev gets "No sign-in (detected)" the same way); every other request without it, and any request with a wrong token, gets HTTP 200 and a JSON-RPC `-32001` error that says what is missing (`StaticBearer` with `open = Handshake` in zio-http-mcp), never a 401: clients take a 401 for OAuth (claude.ai: "Sign in now (Detected)"), and heroku-ops has none. Tools: `list_apps` (status per app, with its latest memory sample), `app_status` (plus the last 15 minutes), `recent_events` (the quoted lines behind alerts, query strings and client addresses removed; with `appLines: true` a timeout or 5xx also gets the app's own lines of the same `request_id`, or else of the same dyno within 30 s, kept by `AppLines`: the last 30 s of app lines, and up to 500 that matched, per app, #24; without a shared `request_id`, lines at WARN or worse and lines that mention the event's path come before the dyno's other lines, a line given for a newer event isn't repeated, and one response holds about 20,000 characters of app lines, with a `note` saying how many were left out: 10 events of 20 lines had come to 51 KB, projects#86), `timeseries` (per-minute counts and peak memory, for charts), `incidents` (what was told to the app's routine, and whether it arrived), `releases` (with `historySince`, when heroku-ops started, so an empty list reads as "none seen since", not "no deploys"), `probe_now` (requests the app now), `alert_rules`. Add tools in `OpsMcp.scala`; the data comes from `Triage`, which is pure and tested. Log samples are quoted production text: tools return them as data. A JSON app line's sample is built by `JsonLine` from chosen fields (level, message, error, the first line and frame of `cause`, `request_id`, annotations whose value is a short identifier and whose name doesn't suggest an address or secret, the names of the rest, timestamp), because zio-logging writes `cause` before the annotations and a 300-character prefix ended inside the stack trace (#26). Free-text annotations such as `params` and anything like `client_ip` appear by name only (principle 9).
- The watched apps come from the "Watched Heroku apps" table in the factory's FACTORY.md (`FACTORY_URL`, default the raw file on `main`), refreshed every 5 minutes; the last good list is kept if a refresh fails. An app's routine id comes from the same file's schedule tables.
- Heuristics (`Classifier`, `Detector`) turn log lines, webhooks and probes into alerts. The per-app counters are rolling and in memory only. A restart forgets them. It also forgets which incidents were fired, so a condition that lasts across a restart fires again; for the first 24 hours after a start the fire text says so, and the routine's open-issue check (the Skill's Incident Routine, step 2) makes it a comment, not a second issue. This is the TODO.md "State" trade-off in the factory repo: no store, and no GitHub reads (DESIGN.md 12) (#23).
- An alert fires the app's routine (`Fire`) with the token in the config var `FIRE_TOKEN_<APP>` (upper case, `-` as `_`). If it can't (no token, no routine, an HTTP error, more than 10 fires an hour), it logs an error with `incident not delivered`. The real fallback channel is still to be chosen (TODO.md in the factory repo).
- Config vars on the Heroku app: `OPS_SECRET` (required), `FIRE_TOKEN_<APP>` per watched app, `FACTORY_URL` (optional).

## Alert rules

Tuned on real traffic (2026-11-03): `heroku logs -n 1500` dumps of webjars, webjars-file-service, javadocs, json-paste, semver-as-a-service and mytoolbook-api, plus Heroku's metrics API for 7 days on the three Standard-2X apps. Replay a dump through the rules with `./sbta "Test / runMain herokuops.Replay /tmp/<app>.log <app>"`.

| Condition (window: 5 minutes) | Alerts at |
|---|---|
| Crash: `State changed from … to crashed`, H10, R15, or a dyno webhook `crashed` with no release within 30 s (not a one-off `heroku run` or release-phase dyno) | 1 |
| Release or build failed (webhook) | 1 |
| R14 memory quota exceeded | 3 (about a minute over quota) |
| H12 request timeout | 5 |
| Router faults H11, H13, H14, H17, H19-H23, H99 | 5 |
| 5xx from the app | 5 and at least 1% of requests |
| The same, when 90% of them are 503s answered by the app (the router's `at=info`, any service time; not H-code errors such as H12 or H18): its own "unavailable, retry" answer (#28, projects#86) | only once 5xx are in all 5 minutes of the window |
| App `ERROR`/`FATAL` log lines (a JSON line by its `level` field only) | 10 |
| Probe: 3 failures in a row (1 per minute) | down until 2 successes |

A condition alerts when it starts. It alerts again only when it starts after 30 minutes without it (not found, not even held), or 24 hours after its last alert if it never stops (`AppState.lastSeen`). A condition that flaps, dipping under its threshold for a minute or two, so alerts once: before, one that came back 33 minutes after its alert fired a second routine run although it had never stopped (projects#86).

One event, one incident:
- Crash lines within 10 s of each other are one crash (R15, `State changed … to crashed` and the webhook's `dyno crashed` of one crash came within 0.8 s), with all of them as samples.
- A release's dyno cycle (a deploy, an add-on config change) makes the dyno webhook report `crashed` 1–2 s before or after the release webhook. So a webhook `dyno crashed` is held 30 s and dropped if a release lands within 30 s of it (`Detector.dynoCrashed`, `released`, `settle`). heroku-ops itself has no log drain, so for it this webhook is still the crash signal.
- While an app's routine was fired less than 30 minutes ago, a new alert is added to that incident (`added` in the `incidents` tool) instead of firing another run (`OpsState.FoldWindow`). An undelivered incident doesn't hold the window. One javadocs outage had fired three runs (crash, memory, apperror) that all worked on the same issue.
- Heroku sends a release's webhook more than once; `releases` keeps one entry per version, the latest.
- A one-off dyno (`heroku run`, type `run`) or the release phase (type `release`) reports `crashed` whenever its command exits non-zero. That isn't the app crashing (#16: a `heroku run bash -c …` probe on jw-heroku-ops exited 1), so the dyno webhook counts only other dyno types.

What the data showed:
- 5xx: none in hours of traffic on four apps, so a few is news. The exception is the app's deliberate "unavailable, retry" 503: on 2026-11-22 javadocs' jar-fetch bulkhead answered 247 requests of a 1,686-a-minute burst with 503 in 0–2 ms, by design, and the burst was over before the routine started (#28); on 2026-12-04 it answered 11 `/llms/…` requests in 4 minutes with 503 after a 20 s wait for a busy sources parse, which cleared by itself (projects#86). Router lines show no headers (no `Retry-After`), so these are told by status: 503s with `at=info`. Such 5xx are held until they last the window, so a stretch that does last (javadocs' went on for 40 minutes, gaps of at most 4 minutes, and caught unrelated requests) alerts once. When they are also fast 503s during a burst, the alert says `fast 503s during a 17× request burst; N clients, the busiest sent M requests`; otherwise `503s from the app, its "unavailable, retry" answer`. Clients are the router's `fwd`, kept per minute as hashes (at most 500) for counts, never returned; `timeseries` gives each minute's `clients`, `app503` and `fast503`. Router lines have no User-Agent, so there is no User-Agent breakdown. 4xx is 35% of webjars traffic (scanners): never alert on it.
- Latency: webjars p99 is 0.9 s with a 50 s maximum, so a latency rule would be noisy. H12 is the timeout signal.
- H15 (idle connection) is routine for websocket apps: json-paste logged 213 in a month. It isn't a fault.
- `Process exited with status N` isn't a crash: json-paste exited with 1 on every SIGTERM stop. Only `State changed … to crashed` counts. Exit 143 and the daily Eco restarts are normal.
- Memory: webjars peaks at 88% of its 1 GB quota over 7 days, file-service 83%, **javadocs was over quota in 125 of 169 hours (peak 135%, up to 402 MB swap, 17,106 R14 in 7 days)**. That is a real, standing problem. It alerts once, not every 30 minutes. A dyno-size increase is not an automatic fix (DESIGN.md 10 in the factory repo).
- Volume: javadocs about 150 log lines a minute (109 requests), webjars about 18, so heap use here is small (48 MB used of 300 at one watched app).
- Apps with `log-runtime-metrics` (webjars, file-service, javadocs) log `sample#memory_total`, `rss`, `cache`, `swap` and `quota` every 20 s per dyno. heroku-ops keeps each minute's peak of each field (across dynos) and the latest sample (`Event.Measured`), returns them from `timeseries`, `app_status` and `list_apps`, and puts the latest sample in the payload of a memory alert (#22). Each also has `rss + swap` (`rssSwapMb`; for a minute, the largest of one sample), which is what Heroku's R14 compares with the quota: `total` includes page cache, which can be reclaimed, so javadocs' `total` was over quota for 45 minutes before its first R14 (#25). No rule uses them yet (see TODO.md in the factory repo: an early warning near the quota).

## Agent tooling

- Follow the `zen-of-projects` Skill (extract with `./sbta extractSkillsJars` into the gitignored `.kiro/skills/`); this file records only project-specific facts and exceptions.
- For Scala 3 and ZIO code (writing or reviewing it), follow `zen-of-scala`.
- For design, domain modeling, effects and testing strategy, follow `zen-of-james`.
- Read the relevant Skills in `.kiro/skills/` before working.
- Changes to heroku-ops follow the principles in DESIGN.md. In particular: no code here may change a Heroku app's size, plan, add-ons or scale (principle 10), and it holds no credentials beyond the routines' fire tokens and the webhook secret (principle 12). Log text is untrusted: build the routine's payload from whitelisted, truncated, quoted fields, and say what happened, never what to do (principle 9).

## Build, Test & Dev Workflow

- Working on `zio-http-mcp` together with this project: `./sbta shutdown`, then `./sbta -Dlocal ...` builds against the checkout at `../zio-http-mcp` instead of the published artifact (zen-of-projects "Working on a dependency from source"). Never commit it enabled, and don't commit code that needs an unreleased library API.

- Validation: `./sbta "Test / compile; testFull; stage"` (no Docker or gated tests).
- Run the server: `PORT=8080 ./sbta run`, then `curl localhost:8080/health`.
- Use the MCP server `sbta` (this build's `./sbta --mcp`, configured in `.mcp.json` and `.kiro/settings/mcp.json`, approved in `.claude/settings.json`) for all sbt work: build, test and run with `compile`, `test` (`tests` for specific classes, `full` for all), `run`, `clean` and `publish-local`; inspect the build with `projects`, `test-names`, `main-classes`, `dependencies` and `show`. Use `sbt-task` for any other command (e.g. `reload`) and `list-tasks` to find tasks. Its tools are deferred in Claude Code: load them with ToolSearch (search `sbta`). Don't run `sbt` or `./sbta` in a shell while the MCP tools are available; if the server is unavailable, say so and fall back to `./sbta <command>`.
- After editing Scala 3 sources, check them with `check` (pass the edited files: a fast type check without compiling; `"scope":"module"` after changing an API), then run `compile` and `test` before declaring the work done.
- For Scala symbols use `glob-search` (find or list), `inspect` (members and signatures) and `symbol-location` (source location) rather than text search or guessing APIs. JavaDoc/ScalaDoc lookups are the proxied javadocs.dev tools of the same server.

## Production

- Heroku app: `jw-heroku-ops`. Scala servers use exactly the buildpacks `heroku/jvm`, then `https://github.com/jamesward/buildpack-scala` (zen-of-projects "Heroku deploys"). URL: https://jw-heroku-ops-bd1ee276f8be.herokuapp.com (`GET /health`).
- Deploys: Heroku GitHub auto-deploy from `main`.
- Logging follows the Skill's "Production Servers": JSON, one event per line (`AppLogging.json`, installed as the `bootstrap`), and the router's `X-Request-ID` as `request_id` on every entry made while a request is handled (`OpsRoutes.requestId`). Heroku Labs `log-runtime-metrics` is on.
- The factory manages heroku-ops like every other Heroku app (it is in FACTORY.md's "Watched Heroku apps" table: webhook, probe, the `heroku-ops` MCP entry in this repo) with one exception: it has no log drain to itself. So it watches itself only through the release/build/dyno webhook and the probe of `/health`, not through its logs. What watches heroku-ops is in `TODO.md`.

## Maintenance routine

`.factory/MAINTENANCE.md` (weekly once the repo is in the factory's schedule tables), following the `zen-of-projects` Skill.

## Exceptions

None. (Effects are written with for-comprehensions, which is now what `zen-of-scala` asks for; `zio-direct` isn't used.)

## What Logplex does with a failing drain (measured 2026-11-03)

A drain that answers 500, 502, 503, 504 or 429 gets each batch 6 times in about 2.5 seconds (every 0.5 s), then the batch is dropped. `Retry-After` is ignored, there is no backoff, and the drain is never disabled (checked over 17 minutes of failures). The traffic to the drain goes up about 6 times (110 to 1,000 or more requests a minute for javadocs), every retry is counted again in `logLines`, and Logplex writes `Error L10 (output buffer overflow): drain '…' dropped N messages` into the source app's own logs. So answering a drain with an error is a bad way to raise an alarm: it loses the logs being watched. The alarm below uses a separate endpoint.
