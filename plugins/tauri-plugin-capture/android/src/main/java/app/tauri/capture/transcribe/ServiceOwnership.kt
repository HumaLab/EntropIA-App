package app.tauri.capture.transcribe

/**
 * T5 S6 (REG-001, S4): pure ownership for [TranscriptionService].
 *
 * The service had two racy owners: the plugin reservation
 * ([TranscriptionController.tryReserve]) and the service's own
 * `jobStartId`/`latestStartId`. The terminal `stopSelf()` (no id)
 * could then kill a newer queued start, or a refused second start
 * could strand the reservation forever. All ownership lives here so
 * it is JVM-testable ([ServiceOwnershipTest]):
 *
 * - [noteStart] records every delivered start id (including `CANCEL`,
 *   which never stops directly); the terminal stop uses that latest
 *   id (`stopSelf(latest)`), never plain `stopSelf()`, so a newer
 *   queued start survives (a stale id is a no-op).
 * - [claim] is the single synchronous ownership gate on the main
 *   thread: refusal is `busy || launching`, where `launching` covers
 *   the window between the claim and `controller.start` returning
 *   (during which `isBusy()` is still false). A start arriving while
 *   `!busy && !launching` takes over ownership; the old worker's
 *   [release] then skips.
 * - [launched] clears `launching` once `controller.start` returns
 *   (success, `busy`, or `models_missing` alike).
 * - [release] is the single terminal gate: when the caller still owns
 *   the service it clears owner + `launching` and, only while the
 *   controller is idle, returns the latest id for `stopSelf(id)`.
 *   A newer queued start survives because the id is stale for it.
 * - [timeoutStopId] always yields an id: after `onTimeout` the
 *   service must stop even when ids mismatch or nothing is owned.
 */
class ServiceOwnership {
  private val lock = Any()
  private var owner: Int = 0
  private var latest: Int = 0
  private var launching: Boolean = false

  /** Records every delivered start id (every `onStartCommand`). */
  fun noteStart(id: Int) {
    synchronized(lock) { latest = id }
  }

  /**
   * Synchronous ownership gate (main thread). Records [startId] as
   * latest; returns true when this start now owns the service, false
   * when refused (`busy || launching`). A refused start must not
   * touch job state; an accepted start sets `launching` until
   * [launched]. While `!busy && !launching` a new start takes over a
   * stale owner (finish window); the old worker's [release] skips.
   */
  fun claim(startId: Int, busy: Boolean): Boolean {
    synchronized(lock) {
      latest = startId
      if (busy || launching) return false
      owner = startId
      launching = true
      return true
    }
  }

  /** Clears `launching` once `controller.start` has returned. */
  fun launched() {
    synchronized(lock) { launching = false }
  }

  /**
   * Terminal gate (worker `finally` and early-failure paths). When
   * [startId] still owns the service, clears owner + `launching` and
   * returns the latest id for `stopSelf(id)` — but only while the
   * controller is idle (`busy == false`). Returns null when not the
   * owner (takeover won: skip everything) or while busy (owner is
   * still cleared so a later start can proceed; the wake/foreground
   * stay for the running job and are reused by the next owner).
   */
  fun release(startId: Int, busy: Boolean): Int? {
    synchronized(lock) {
      if (owner != startId || startId == 0) return null
      owner = 0
      launching = false
      if (busy) return null
      return latest
    }
  }

  /** True while any start owns the service. */
  fun hasOwner(): Boolean = synchronized(lock) { owner != 0 }

  /** True when [id] is the current owner. */
  fun isOwner(id: Int): Boolean = synchronized(lock) { owner == id && id != 0 }

  /**
   * Stop id for `onTimeout`: always yields an id (the latest seen, or
   * [timeoutId] when nothing was ever delivered) so the service stops
   * promptly instead of crashing the app.
   */
  fun timeoutStopId(timeoutId: Int): Int = synchronized(lock) {
    if (latest != 0) latest else timeoutId
  }

  fun ownerForTest(): Int = synchronized(lock) { owner }

  fun latestForTest(): Int = synchronized(lock) { latest }

  fun launchingForTest(): Boolean = synchronized(lock) { launching }
}
