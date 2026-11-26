package app.tauri.capture.ml

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R3-001/R2-003 per-model download job registry (pure JVM, no Android
 * imports): one [Job] holder (future, cancel flag, progress) per model
 * id, removed only by its owner through an identity check.
 *
 * The previous three id-keyed maps (`modelJobs`, `modelCancel`,
 * `modelProgress`) cleaned up unconditionally by id, so a restarted
 * download right after cancel lost its cancel flag and progress when
 * the stale task's `finally` ran. Here the stale task can only remove
 * its own holder ([finish] compares by identity), the progress callback
 * writes to the owner holder (never to a shared id key), and [cancel]
 * hands the old holder back flagged while freeing the slot for a fresh
 * restart. Pinned in `ModelJobsTest`.
 */
class ModelJobs {

  /** One download attempt: the task writes only to its own holder. */
  class Job {
    val cancel = AtomicBoolean(false)

    @Volatile
    var future: Future<*>? = null

    @Volatile
    var bytesDone: Long = 0L

    @Volatile
    var totalBytes: Long = 0L

    fun isLive(): Boolean = future?.isDone == false
  }

  private val jobs = ConcurrentHashMap<String, Job>()

  /**
   * Atomically claims the slot for a new download: null when a live job
   * already owns it (the caller rejects with "already running").
   * A finished job frees its slot implicitly: the next [start] replaces
   * the dead holder with a fresh one.
   */
  fun start(id: String): Job? = synchronized(this) {
    val current = jobs[id]
    if (current != null && current.isLive()) return null
    val job = Job()
    jobs[id] = job
    job
  }

  /** Current holder, if any (drives `list_models` progress). */
  fun get(id: String): Job? = jobs[id]

  /** True while a live job owns the slot. */
  fun isBusy(id: String): Boolean = jobs[id]?.isLive() == true

  /**
   * Settles a task: removes the slot only when [owner] still holds it.
   * A stale task (cancelled, superseded by a restart) never clears the
   * new job. Returns true when the slot was owned and removed.
   */
  fun finish(id: String, owner: Job): Boolean = synchronized(this) {
    if (jobs[id] === owner) {
      jobs.remove(id)
      true
    } else {
      false
    }
  }

  /**
   * Best-effort cancel: flags the holder, interrupts its future, and
   * frees the slot so a restart can claim a fresh holder immediately.
   * The stale task's late [finish] is then a no-op by identity. Null
   * when no holder exists.
   */
  fun cancel(id: String): Job? = synchronized(this) {
    val job = jobs.remove(id) ?: return null
    job.cancel.set(true)
    try {
      job.future?.cancel(true)
    } catch (_: Exception) {
      // Best-effort: the cancel flag still stops the task's settle path.
    }
    job
  }
}
