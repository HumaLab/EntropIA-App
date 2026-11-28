package app.tauri.capture

/**
 * T15 S6-S7 pure stop/start/pause/resume ordering gate (JVM-testable, no
 * Android imports).
 *
 * A low-space tick stop runs on the background worker while user
 * stop/pause/resume/start arrive on the main or plugin threads. The gate
 * keeps the stop idempotent and ordered: a second stop while one is in
 * flight dedupes, and pause/resume/start refuse while stopping instead
 * of racing the pending finalize, so no final flush is lost and no new
 * recording interleaves with the truncation of the previous file.
 * Callers evaluate these under the controller monitor; the `stopping`
 * flag itself is the scheduler's lock-free stop claim.
 */
internal object RecordingTickStopMachine {
  fun canClaimStop(state: String, stopping: Boolean): Boolean {
    if (stopping) return false
    return state == RecordingController.STATE_RECORDING ||
      state == RecordingController.STATE_PAUSED
  }

  fun canStart(state: String, stopping: Boolean, btStarting: Boolean): Boolean {
    if (stopping || btStarting) return false
    return state != RecordingController.STATE_RECORDING &&
      state != RecordingController.STATE_PAUSED
  }

  fun canPause(state: String, stopping: Boolean): Boolean {
    if (stopping) return false
    return state == RecordingController.STATE_RECORDING
  }

  fun canResume(state: String, stopping: Boolean): Boolean {
    if (stopping) return false
    return state == RecordingController.STATE_PAUSED
  }
}
