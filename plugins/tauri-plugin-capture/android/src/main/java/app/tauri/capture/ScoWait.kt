package app.tauri.capture

/**
 * B2 pure SCO-wait decisions (JVM-testable, no Android imports).
 *
 * A Bluetooth headset mic records only over SCO. The route request is
 * async: on API 31+ `setCommunicationDevice` just selects, and the stack
 * confirms via `OnCommunicationDeviceChangedListener`; below 31
 * `startBluetoothSco` connects later and the app hears
 * `ACTION_SCO_AUDIO_STATE_UPDATED`. The recorder must wait for the
 * confirmation (off the main thread) instead of racing `prepare()`:
 * up to [COMM_TIMEOUT_MS] for the communication device id to match, up
 * to [SCO_TIMEOUT_MS] for SCO_AUDIO_STATE_CONNECTED. A timeout clears the
 * route and falls back to the built-in mic (`inputFallback`), never
 * failing the start.
 *
 * SCO state constants mirror `AudioManager` (`SCO_AUDIO_STATE_ERROR = -1`,
 * `DISCONNECTED = 0`, `CONNECTED = 1`, `CONNECTING = 2`; pinned by
 * `ScoWaitTest`) so this file stays import-free.
 */
object ScoWait {
  /** API 31+ wait for `getCommunicationDevice().id` to match (ms). */
  const val COMM_TIMEOUT_MS = 3_000L

  /** Pre-31 wait for SCO_AUDIO_STATE_CONNECTED (ms). */
  const val SCO_TIMEOUT_MS = 5_000L

  const val SCO_STATE_ERROR = -1
  const val SCO_STATE_DISCONNECTED = 0
  const val SCO_STATE_CONNECTED = 1
  const val SCO_STATE_CONNECTING = 2

  /** True when the stack already routes to the expected device id. */
  fun isCommunicationReady(currentId: Int?, expectedId: Int): Boolean =
    currentId == expectedId

  /** Only CONNECTED counts as an up SCO link. */
  fun isScoConnected(state: Int): Boolean =
    state == SCO_STATE_CONNECTED

  /** True once the wait budget is exhausted (deadline inclusive). */
  fun hasTimedOut(startMs: Long, nowMs: Long, timeoutMs: Long): Boolean =
    nowMs - startMs >= timeoutMs

  /** A timeout without readiness falls back to the built-in mic. */
  fun shouldFallbackOnTimeout(timedOut: Boolean, ready: Boolean): Boolean =
    timedOut && !ready

  /**
   * R1: a stale wait (superseded generation) stands down WITHOUT touching
   * btStarting or the route — stop() already cleared them, and the newer
   * start owns both now.
   */
  fun shouldStandDown(gen: Long, startGen: Long): Boolean = gen != startGen

  /**
   * R3 pure decision: a second start while the wait is in flight reuses
   * the pending path instead of creating a new file (JVM-tested). Lives
   * here — not on the controller — so plain JVM tests can call it without
   * initializing Android state.
   */
  fun pendingPathForStart(isStarting: Boolean, pendingPath: String?): String? =
    if (isStarting && pendingPath != null) pendingPath else null

  /**
   * T13 S5c exact Spanish rejection when a resume arrives during the BT
   * wait. Single source for the plugin guard and the service race cleanup;
   * `errors.ts` maps it to friendly es/en text (vitest-pinned).
   */
  const val RESUME_BT_CONNECTING_ES =
    "Se está conectando el micrófono; esperá unos segundos y probá de nuevo"

  /**
   * T13 S5c pure resume gate (JVM-tested, import-free): a resume may begin
   * only when no BT wait is in flight and no recording is active.
   * `state` mirrors `RecordingController` (`idle`/`recording`/`paused`/
   * `error`); literals keep this file import-free like the SCO constants.
   * `error` may proceed: the resume path clears it via `resetError`, like
   * `start()` (which only ignores `recording`/`paused`/`btStarting`).
   */
  fun canBeginResume(isStarting: Boolean, state: String): Boolean =
    !isStarting && state != "recording" && state != "paused"
}
