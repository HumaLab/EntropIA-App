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
