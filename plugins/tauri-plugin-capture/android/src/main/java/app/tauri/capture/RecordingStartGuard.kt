package app.tauri.capture

/**
 * T15 S5c snapshot for the start decision: `state` and the BT-wait flag
 * plus whether a stop still finalizes the previous file. Read together
 * under the controller monitor (see `RecordingController.startSnapshot`)
 * so the plugin never reserves while `start()` would reject.
 */
data class StartSnapshot(
  val state: String,
  val isStarting: Boolean,
  val isStopping: Boolean
)

/**
 * T32 S6 start guard (JVM-testable, no Android imports).
 *
 * A finished recording must be adopted ONLY by the interview that started
 * it. The plugin used to resolve an already-live recording's path — or a
 * start's pending Bluetooth-wait path — into a NEW `start_recording`
 * call, so another interview bound that file into its own claim and a
 * later stop registered it there. The command carries no caller identity,
 * so a second start can never be proven to be the same interview's retry:
 * every start while a recording is live or a start is still in flight is
 * refused. The first caller already holds its path (starts resolve
 * optimistically).
 *
 * `state` mirrors `RecordingController` (`idle`/`recording`/`paused`/
 * `error`); literals keep this file import-free like [ScoWait].
 */
object RecordingStartGuard {
  /** Exact Spanish rejection (already mapped in `errors.ts`). */
  const val ACTIVE_START_ES = "Ya hay una grabación activa"

  /**
   * T15 S5c exact Spanish rejection while a stop still finalizes.
   * Single source for the plugin guard and `RecordingController.start()`
   * (also mapped in `errors.ts`).
   */
  const val STOPPING_ES = "Se está cerrando la grabación; probá de nuevo en unos segundos"

  /**
   * Spanish rejection when a start must not proceed, null when it may.
   * A live recorder refuses with [ACTIVE_START_ES]; an in-flight BT wait
   * refuses with [ScoWait.RESUME_BT_CONNECTING_ES] (also mapped); a
   * finalizing stop refuses with [STOPPING_ES]. `error` and `idle` with
   * no wait and no finalizing stop may proceed, like `start()`.
   */
  fun refuseStart(state: String, isStarting: Boolean, isStopping: Boolean): String? = when {
    state == "recording" || state == "paused" -> ACTIVE_START_ES
    isStarting -> ScoWait.RESUME_BT_CONNECTING_ES
    isStopping -> STOPPING_ES
    else -> null
  }

  /** Snapshot overload for [StartReservation.tryReserve] callers. */
  fun refuseStart(snapshot: StartSnapshot): String? =
    refuseStart(snapshot.state, snapshot.isStarting, snapshot.isStopping)
}

/**
 * L20 R3-002: the plugin used to check the recorder with two loose reads
 * (`status().state` + `isStarting()`) and resolve success right after
 * queueing the start intent, so a second start/resume with a Bluetooth mic
 * in between could arm `btStarting` while the UI was already told it
 * continued. A start is now reserved in one synchronized step: [tryReserve]
 * takes the reservation only when [RecordingStartGuard.refuseStart] allows
 * the start, and the service [releases][release] it after `start()` fixed
 * the state. Pure JVM, no Android imports.
 *
 * T15 S5c: the snapshot also carries the finalizing-stop flag, so a start
 * arriving while `start()` would reject with [RecordingStartGuard.STOPPING_ES]
 * is refused before reserving and before any intent is queued.
 */
class StartReservation {
  private var held = false

  /**
   * Reserves the start in one synchronized step: null when taken, the
   * existing [RecordingStartGuard] rejection otherwise (live recorder,
   * in-flight BT wait, or finalizing stop). A refusal never takes the
   * reservation; an already held reservation refuses with
   * [RecordingStartGuard.ACTIVE_START_ES].
   *
   * [snapshot] returns the recorder's [StartSnapshot]. It is read under
   * this lock, only once no reservation is held, so it always sees what
   * the previous holder's `start()` fixed before the service released
   * (never a stale pre-lock read).
   */
  @Synchronized
  fun tryReserve(snapshot: () -> StartSnapshot): String? {
    if (held) return RecordingStartGuard.ACTIVE_START_ES
    val snap = snapshot()
    RecordingStartGuard.refuseStart(snap)?.let { return it }
    held = true
    return null
  }

  /** Frees the reservation (idempotent): the service calls it after `start()`. */
  @Synchronized
  fun release() {
    held = false
  }
}

/**
 * T16 S5c start gate (JVM-testable, no Android imports). Owns the plugin
 * wiring protocol both `doStartRecording` and `doResumeInterrupted` share:
 * reserve with the joint snapshot, run the pre-intent work while holding
 * the reservation, and release unless the intent was handed to the system
 * (the service releases after `start()` fixed the state). `StartGateTest`
 * pins this protocol (refusals, release on failure, held on hand-off); it
 * cannot see the plugin call sites, which need an Android Activity, so a
 * call site that stops using the gate is caught only by review and E2E.
 *
 * `body` returns true only once the start intent was handed to the system;
 * every earlier return (room check, missing original, recover failure,
 * intent exception) rejects inside `body` and returns false so the gate
 * releases. A throwing `body` releases and rethrows for the caller's
 * catch to report. `body` must return true right after the hand-off,
 * with nothing that can throw in between: answering the caller
 * (`invoke.resolve`) happens after `run` returns, so a failing answer
 * can never free the reservation while the intent is still queued.
 * The snapshot is read only inside the reservation lock
 * via [StartReservation.tryReserve].
 */
object StartGate {
  fun run(
    reservation: StartReservation,
    snapshot: () -> StartSnapshot,
    reject: (String) -> Unit,
    body: () -> Boolean
  ) {
    val refusal = reservation.tryReserve(snapshot)
    if (refusal != null) {
      reject(refusal)
      return
    }
    var sent = false
    try {
      sent = body()
    } finally {
      if (!sent) reservation.release()
    }
  }
}
