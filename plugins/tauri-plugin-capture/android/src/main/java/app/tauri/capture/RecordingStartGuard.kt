package app.tauri.capture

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
   * Spanish rejection when a start must not proceed, null when it may.
   * A live recorder refuses with [ACTIVE_START_ES]; an in-flight BT wait
   * refuses with [ScoWait.RESUME_BT_CONNECTING_ES] (also mapped). `error`
   * and `idle` with no wait may proceed, like `start()`.
   */
  fun refuseStart(state: String, isStarting: Boolean): String? = when {
    state == "recording" || state == "paused" -> ACTIVE_START_ES
    isStarting -> ScoWait.RESUME_BT_CONNECTING_ES
    else -> null
  }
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
 */
class StartReservation {
  private var held = false

  /**
   * Reserves the start in one synchronized step: null when taken, the
   * existing [RecordingStartGuard] rejection otherwise (live recorder or
   * in-flight BT wait). A refusal never takes the reservation; an already
   * held reservation refuses with [RecordingStartGuard.ACTIVE_START_ES].
   *
   * [snapshot] returns the recorder's `state` and whether a BT wait is in
   * flight. It is read under this lock, only once no reservation is held,
   * so it always sees what the previous holder's `start()` fixed before
   * the service released (never a stale pre-lock read).
   */
  @Synchronized
  fun tryReserve(snapshot: () -> Pair<String, Boolean>): String? {
    if (held) return RecordingStartGuard.ACTIVE_START_ES
    val (state, isStarting) = snapshot()
    RecordingStartGuard.refuseStart(state, isStarting)?.let { return it }
    held = true
    return null
  }

  /** Frees the reservation (idempotent): the service calls it after `start()`. */
  @Synchronized
  fun release() {
    held = false
  }
}
