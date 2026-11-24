package app.tauri.capture

import android.os.StatFs
import java.io.File

/**
 * T5 S5a thin StatFs reader (Android only, no logic: decisions live in
 * [StorageGuard] so they stay JVM-testable).
 *
 * Unknown space reads as [Long.MAX_VALUE]: the guards only act on measured
 * low space, so a transient StatFs failure never blocks or stops a
 * recording on its own.
 */
internal object StorageStat {
  /** Null when the volume cannot be read; the UI omits unknown room. */
  fun freeBytesOrNull(dir: File): Long? {
    return try {
      StatFs(dir.path).availableBytes.coerceAtLeast(0L)
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Fail-open for guards: unknown reads as abundant, so a transient
   * StatFs failure alone never blocks or stops a recording.
   */
  fun freeBytes(dir: File): Long = freeBytesOrNull(dir) ?: Long.MAX_VALUE
}
