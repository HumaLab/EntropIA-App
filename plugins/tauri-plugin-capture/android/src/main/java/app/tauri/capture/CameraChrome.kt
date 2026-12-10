package app.tauri.capture

/**
 * I7 S10/S12/S13 camera chrome state (pure, JVM-tested): the armed
 * delete window. The first tap on the trash arms a 5 s window (the
 * activity shows the «¿Eliminar la última toma? (N s)» pill with a
 * draining progress); the second tap inside the window deletes the
 * last shot, anything else disarms. The clock defaults to wall time
 * so the activity needs no ticker math; tests inject exact stamps.
 */
class CameraChrome {
  companion object {
    /** Armed window (I7: 5 s with a visible countdown). */
    const val ARM_TIMEOUT_MS = 5_000L
  }

  private var armedAtMs: Long? = null

  /** First tap: open (or restart) the delete window. */
  fun arm(nowMs: Long = System.currentTimeMillis()) {
    armedAtMs = nowMs
  }

  /** Timeout, new shot, empty session or confirmed delete: close it. */
  fun disarm() {
    armedAtMs = null
  }

  /** True while a confirm tap deletes the last shot. */
  fun isArmed(nowMs: Long = System.currentTimeMillis()): Boolean {
    val armedAt = armedAtMs ?: return false
    return nowMs - armedAt < ARM_TIMEOUT_MS
  }

  /** Milliseconds left in the window (0 when closed). */
  fun remainingMs(nowMs: Long = System.currentTimeMillis()): Long {
    val armedAt = armedAtMs ?: return 0L
    return (ARM_TIMEOUT_MS - (nowMs - armedAt)).coerceAtLeast(0L)
  }

  /** Whole seconds for the pill label, ceiling so 4.2 s still reads 5 s. */
  fun remainingSeconds(nowMs: Long = System.currentTimeMillis()): Int {
    val left = remainingMs(nowMs)
    if (left <= 0L) return 0
    return ((left + 999L) / 1_000L).toInt()
  }

  /** Remaining fraction for the draining progress (1 = just armed). */
  fun progress(nowMs: Long = System.currentTimeMillis()): Float {
    if (armedAtMs == null) return 0f
    return (remainingMs(nowMs).toFloat() / ARM_TIMEOUT_MS.toFloat()).coerceIn(0f, 1f)
  }
}
