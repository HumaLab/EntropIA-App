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
}
