package app.tauri.capture

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T15 S6-S7 tick scheduler with injectable executor and clock
 * (JVM-testable, no Android imports).
 *
 * Production wires a single-thread background worker plus the main-looper
 * poster: the tick cadence stays on the main thread but every StatFs
 * read, guard check, truncation and sidecar write runs on the worker,
 * and notification updates post back to main. Ticks are single-flight:
 * while one worker tick is still scanning a hundreds-of-MB file, the
 * next cadence drops instead of queueing behind it. The stop claim is
 * idempotent: only the first low-space or user stop finalizes, the rest
 * dedupe until [finishStop] releases the gate.
 */
internal class RecordingTickScheduler(
  private val ioExecutor: Executor,
  private val clock: () -> Long
) {
  private val tickInFlight = AtomicBoolean(false)
  private val stopInFlight = AtomicBoolean(false)

  /**
   * Runs [work] on the worker unless the previous tick is still running.
   * Returns true when accepted, false when dropped.
   */
  fun requestTick(work: Runnable): Boolean {
    if (!tickInFlight.compareAndSet(false, true)) return false
    try {
      ioExecutor.execute {
        try {
          work.run()
        } finally {
          tickInFlight.set(false)
        }
      }
    } catch (_: Exception) {
      tickInFlight.set(false)
      return false
    }
    return true
  }

  /** Claims the single stop finalize; false when one is already in flight. */
  fun tryClaimStop(): Boolean = stopInFlight.compareAndSet(false, true)

  /** Releases the stop gate after the finalize (success or dedupe). */
  fun finishStop() {
    stopInFlight.set(false)
  }

  fun isStopping(): Boolean = stopInFlight.get()

  fun nowMs(): Long = clock()
}
