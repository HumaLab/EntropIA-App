package app.tauri.capture

/**
 * T15 S6-S7 pure tick decision (JVM-testable, no Android imports).
 *
 * The 1 s tick shares a single StatFs read between the low-space guard
 * and the notification text. The decision itself is pure so unit tests
 * pin it: stop through the clean user-stop path below the margin (even
 * while paused), refresh the notification/sidecar with room, and skip
 * when idle, errored or while a stop is already in flight (no double
 * stop). Unknown room reads fail-open upstream ([StorageStat] reports
 * `Long.MAX_VALUE`), so they refresh instead of stopping.
 */
internal object RecordingTick {
  /** Tick cadence kept at one second, like the historic handler loop. */
  const val INTERVAL_MS = 1_000L

  /** Session sidecar refresh cadence while recording. */
  const val CHECKPOINT_INTERVAL_MS = 10_000L

  enum class Decision {
    SKIP,
    REFRESH,
    STOP_LOW_SPACE
  }

  fun decide(state: String, freeBytes: Long, stopping: Boolean): Decision {
    if (stopping) return Decision.SKIP
    if (state != RecordingController.STATE_RECORDING &&
      state != RecordingController.STATE_PAUSED
    ) {
      return Decision.SKIP
    }
    return if (StorageGuard.shouldStop(freeBytes)) {
      Decision.STOP_LOW_SPACE
    } else {
      Decision.REFRESH
    }
  }

  /** True once [intervalMs] elapsed since the last checkpoint. */
  fun shouldCheckpoint(nowMs: Long, lastMs: Long, intervalMs: Long = CHECKPOINT_INTERVAL_MS): Boolean {
    return nowMs - lastMs >= intervalMs
  }
}
