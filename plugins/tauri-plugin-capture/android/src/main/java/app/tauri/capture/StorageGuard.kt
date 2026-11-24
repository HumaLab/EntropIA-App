package app.tauri.capture

/**
 * T5 S5a pure storage decisions (JVM-testable, no Android imports).
 *
 * Recording is MediaRecorder AAC-LC ADTS 48 kHz mono 128 kbps in a
 * foreground service (~59 MB/h measured on-device: the nominal 16 kB/s
 * plus ADTS framing and filesystem overhead). Two margins share this file:
 * [MIN_FREE_TO_START_BYTES] refuses a start/resume below 200 MB (~3.4 h of
 * headroom), and [STOP_MARGIN_BYTES] stops an ongoing recording below
 * 50 MB (~53 min of headroom) so the file system stays usable while the
 * recorder drains its buffers. The stop itself reuses the user-stop path,
 * so the file stays a valid ADTS stream.
 */
object StorageGuard {
  /** Refuse start/resume below this free space (StatFs of filesDir). */
  const val MIN_FREE_TO_START_BYTES = 200L * 1024L * 1024L

  /** Stop an ongoing recording below this free space (StatFs of filesDir). */
  const val STOP_MARGIN_BYTES = 50L * 1024L * 1024L

  /** Nominal AAC-LC 128 kbps byte rate (128_000 / 8) for time estimates. */
  const val ESTIMATED_BYTES_PER_SEC = 16_000L

  /** Status/stop reason reported to the UI when space stops a recording. */
  const val STOP_REASON_LOW_SPACE = "low_space"

  /** UI warning threshold (also mirrored in `recording-ui.ts`). */
  const val LOW_SPACE_WARNING_MINUTES = 30L

  /** True when there is room to start (or resume) a recording. */
  fun canStart(freeBytes: Long): Boolean = freeBytes >= MIN_FREE_TO_START_BYTES

  /** True when an ongoing recording must stop to protect the filesystem. */
  fun shouldStop(freeBytes: Long): Boolean = freeBytes < STOP_MARGIN_BYTES

  /** Whole minutes of recording left at [bytesPerSec]; 0 when unknown. */
  fun minutesLeft(freeBytes: Long, bytesPerSec: Long = ESTIMATED_BYTES_PER_SEC): Long {
    if (freeBytes <= 0L || bytesPerSec <= 0L) return 0L
    return freeBytes / bytesPerSec / 60L
  }
}
