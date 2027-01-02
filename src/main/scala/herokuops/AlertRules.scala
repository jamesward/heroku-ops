package herokuops

/** The rules in words, built from the detector's constants so the text can't drift from the code. */
object AlertRules:
  val text: String =
    s"""Conditions are counted over the last ${Detector.WindowMinutes} minutes.
       |- crash: "State changed ... to crashed", H10, R15, or a dyno webhook "crashed" with no release within ${Detector.ReleaseRestart.toSeconds} s (1; not one-off `heroku run` or release-phase dynos); lines within ${Detector.CrashLines.toSeconds} s of each other are one crash
       |- releasefailed, buildfailed: from the app webhook (1)
       |- memory: R14 memory quota exceeded (${Detector.threshold(Signal.Memory)})
       |- timeout: H12 request timeout (${Detector.threshold(Signal.Timeout)})
       |- routererror: H11, H13, H14, H17, H19-H23, H99 (${Detector.threshold(Signal.RouterError)})
       |- servererror: 5xx from the app, at least ${Detector.ServerErrorMinimum} and ${(Detector.ServerErrorRatio * 100).toInt}% of requests; when ${(Detector.SheddingShare * 100).toInt}% of them are 503s answered by the app (not router H-codes), however slow, it is the app's own "unavailable, retry" answer, and it alerts only once 5xx are in all ${Detector.WindowMinutes} minutes of the window, unless the app logged a line at WARN or worse with the same request_id for ${(Detector.FailingShare * 100).toInt}% of those 503s (then they are failures and alert at once); when they are also answered within ${Classifier.FastMillis} ms while the busiest minute has ${Detector.BurstFactor.toInt}× the earlier requests per minute, the alert says it is the app shedding a burst
       |- apperror: ERROR log lines, and FATAL in a plain text line; a JSON line counts by its "level" field only; lines with the same request_id count once (${Detector.threshold(Signal.AppError)})
       |- appfatal: a JSON log line whose "level" is FATAL: the app says something is broken until a person fixes it; or a plain text line starting "blood trap:", "blood failure:" or "blood crash:", a Blood binary's crash (${Detector.threshold(Signal.AppFatal)})
       |- probedown: ${Detector.DownAfterFailures} probe failures in a row (one probe a minute); up again after ${Detector.UpAfterSuccesses} successes
       |Not problems: 4xx, slow requests, H15 idle connections, H18/H27 client disconnects, "Process exited with status N" (only "to crashed" counts).
       |An alert fires when a condition starts. It alerts again only when it starts after ${Detector.Cooldown.toMinutes} minutes without it (a condition that flaps, dipping under its threshold for a minute or two, alerts once), or ${Detector.Repeat.toHours} hours after its last alert if it never stops.
       |While an app's routine was started less than ${OpsState.FoldWindow.toMinutes} minutes ago, new conditions are added to that incident instead of starting another run.""".stripMargin
