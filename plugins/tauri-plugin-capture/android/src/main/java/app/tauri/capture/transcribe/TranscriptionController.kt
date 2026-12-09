package app.tauri.capture.transcribe

import app.tauri.capture.ml.ModelStore
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T5 S6: single transcription job at a time (a second `start` while
 * busy reports `busy`, never a second thread). Owns state, progress,
 * phase, result-or-error and the cancel flag; the foreground service
 * mirrors progress into its notification and the plugin commands read
 * snapshots here.
 *
 * D3: the plugin reserves atomically ([tryReserve]) before handing the
 * intent to the system, so two quick starts cannot both resolve
 * `started:true`; the service consumes the reservation in [start].
 * [isBusy] reports only a running job (never the pending
 * reservation) so the owning service start never rejects itself.
 *
 * D1: [requestTimeout] marks the 6 h/day `mediaProcessing` cap
 * (`onTimeout` in the service); a cancelled job then ends as
 * `time_limit` instead of `cancelled`.
 *
 * D2: [runJob] catches [Throwable] (not just [Exception]) so an
 * [Error] (`UnsatisfiedLinkError`, `NoClassDefFoundError`,
 * `StackOverflowError`, …) still ends the job as `internal` instead
 * of stranding `RUNNING` forever with the wake lock held.
 * [enginesLoader] is injectable for that test.
 *
 * The job runs on the shared 4-thread `transcription` pool (the S22
 * bench thread budget for ASR/diarization); ORT intra-op stays at its
 * engine defaults (those files are outside this task's surfaces).
 */
object TranscriptionController {

  const val STATE_IDLE = "idle"
  const val STATE_RUNNING = "running"
  const val STATE_DONE = "done"
  const val STATE_ERROR = "error"

  data class Snapshot(
    val state: String,
    val itemId: String?,
    val progress: Int,
    val phase: String?,
    val result: TranscriptionResult?,
    val errorCode: String?,
    val missingModelIds: List<String> = emptyList()
  )

  private val lock = Any()
  private val pool = Executors.newFixedThreadPool(4) { runnable ->
    Thread(runnable, "transcription").apply { isDaemon = true }
  }

  @Volatile private var state: String = STATE_IDLE
  @Volatile private var itemId: String? = null
  @Volatile private var progress: Int = 0
  @Volatile private var phase: String? = null
  @Volatile private var result: TranscriptionResult? = null
  @Volatile private var errorCode: String? = null
  @Volatile private var missingIds: List<String> = emptyList()
  private val cancelled = AtomicBoolean(false)
  private val timedOut = AtomicBoolean(false)
  @Volatile private var runningItem: String? = null

  /**
   * D3: pending reservation (guarded by [lock]). Set by the plugin's
   * [tryReserve] before `startForegroundService`; consumed by [start].
   */
  @Volatile private var reserved: Boolean = false

  /**
   * D2: engine load seam (defaults to the real loader). Tests inject
   * a thrower (e.g. `UnsatisfiedLinkError`) to prove an [Error] still
   * ends the job instead of stranding `RUNNING`.
   */
  @Volatile
  var enginesLoader: (ModelStore, Boolean) -> TranscriptionEngines? =
    { store, diarize -> TranscriptionEngines.load(store, diarize) }

  fun snapshot(): Snapshot = Snapshot(state, itemId, progress, phase, result, errorCode, missingIds.toList())

  /** Running job only (never the pending reservation). */
  fun isBusy(): Boolean = synchronized(lock) { state == STATE_RUNNING }

  fun requestCancel() {
    cancelled.set(true)
  }

  /** D1: 6 h/day cap fired (`onTimeout`): cancel and end as `time_limit`. */
  fun requestTimeout() {
    timedOut.set(true)
    cancelled.set(true)
  }

  /**
   * D3: atomic reservation ahead of `startForegroundService`. True
   * when taken; false when a job already runs or is reserved (the
   * caller rejects `busy` synchronously, never sending an intent).
   */
  fun tryReserve(): Boolean = synchronized(lock) {
    if (state == STATE_RUNNING || reserved) return false
    reserved = true
    true
  }

  /** Frees a [tryReserve] that never reached [start] (idempotent). */
  fun releaseReservation() {
    synchronized(lock) { reserved = false }
  }

  /** Test hook: clears state, flags, reservation and the loader seam. */
  fun resetForTest() {
    synchronized(lock) {
      state = STATE_IDLE
      itemId = null
      progress = 0
      phase = null
      result = null
      errorCode = null
      missingIds = emptyList()
      runningItem = null
      reserved = false
    }
    cancelled.set(false)
    timedOut.set(false)
    enginesLoader = { store, diarize -> TranscriptionEngines.load(store, diarize) }
  }

  private fun cancelledCode(): String =
    if (timedOut.get()) TranscriptionErrors.TIME_LIMIT else TranscriptionErrors.CANCELLED

  /**
   * Starts one job (only when idle/done/error). Returns null on
   * success, else a stable code: `busy`, or
   * `models_missing:<id>,…` listing the missing installs. Consumes a
   * [tryReserve] when held; a direct start without one still works.
   */
  fun start(
    newItemId: String,
    audioFile: File,
    diarize: Boolean,
    cacheDir: File,
    store: ModelStore
  ): String? {
    synchronized(lock) {
      if (state == STATE_RUNNING) return TranscriptionErrors.BUSY
      reserved = false
      val want = transcriptionModelIds(diarize)
      val missing = want.filter { id ->
        try {
          store.activeSpec(id) == null
        } catch (_: Exception) {
          true
        } catch (_: Throwable) {
          true
        }
      }
      if (missing.isNotEmpty()) return TranscriptionErrors.MODELS_MISSING + ":" + missing.joinToString(",")
      state = STATE_RUNNING
      itemId = newItemId
      runningItem = newItemId
      progress = 0
      phase = TranscriptionPhases.DECODING
      result = null
      errorCode = null
      missingIds = emptyList()
      cancelled.set(false)
      timedOut.set(false)
    }
    pool.execute {
      runJob(newItemId, audioFile, diarize, cacheDir, store)
    }
    return null
  }

  private fun runJob(
    jobItemId: String,
    audioFile: File,
    diarize: Boolean,
    cacheDir: File,
    store: ModelStore
  ) {
    var engines: TranscriptionEngines? = null
    try {
      engines = try {
        enginesLoader(store, diarize)
      } catch (_: OutOfMemoryError) {
        finish(jobItemId, null, TranscriptionErrors.OUT_OF_MEMORY, emptyList())
        return
      } catch (_: Throwable) {
        finish(jobItemId, null, TranscriptionErrors.INTERNAL, emptyList())
        return
      }
      if (engines == null) {
        val want = transcriptionModelIds(diarize)
        val missing = want.filter { id ->
          try {
            store.activeSpec(id) == null
          } catch (_: Exception) {
            true
          } catch (_: Throwable) {
            true
          }
        }
        finish(jobItemId, null, TranscriptionErrors.MODELS_MISSING, missing)
        return
      }
      val want = transcriptionModelIds(diarize)
      val models = want.mapNotNull { id ->
        try {
          val spec = store.activeSpec(id) ?: return@mapNotNull null
          usedModelOf(spec, store)
        } catch (_: Exception) {
          null
        } catch (_: Throwable) {
          null
        }
      }
      if (models.size != want.size) {
        val have = models.map { it.id }.toSet()
        finish(jobItemId, null, TranscriptionErrors.MODELS_MISSING, want.filter { it !in have })
        return
      }
      val diarRunner = if (diarize) {
        SpeakerDiarizerRunner(
          engines.segModel!!, engines.segSha256!!, engines.embModel!!, engines.embSha256!!
        )
      } else {
        null
      }
      val job = TranscriptionJob(
        audioFile = audioFile,
        cacheDir = cacheDir,
        diarize = diarize,
        models = models,
        decoder = AndroidTranscriptionDecoder(),
        vad = SileroVadSession(engines.vad),
        asr = MoonshineAsrRunner(engines.asr),
        diarizer = diarRunner,
        onProgress = { p ->
          progress = p.percent
          phase = p.phase
        },
        isCancelled = { cancelled.get() }
      )
      val out = try {
        job.run()
      } catch (_: OutOfMemoryError) {
        finish(jobItemId, null, TranscriptionErrors.OUT_OF_MEMORY, emptyList())
        return
      } catch (_: Throwable) {
        // D2: an Error inside the pipeline still ends the job.
        if (timedOut.get()) finish(jobItemId, null, TranscriptionErrors.TIME_LIMIT, emptyList())
        else finish(jobItemId, null, TranscriptionErrors.INTERNAL, emptyList())
        return
      }
      when (out) {
        is TranscriptionOutcome.Ok -> finish(jobItemId, out.result, null, emptyList())
        is TranscriptionOutcome.Err -> {
          val code = if (out.code == TranscriptionErrors.CANCELLED) cancelledCode() else out.code
          finish(jobItemId, null, code, out.missingModelIds)
        }
      }
    } catch (_: OutOfMemoryError) {
      finish(jobItemId, null, TranscriptionErrors.OUT_OF_MEMORY, emptyList())
    } catch (_: Throwable) {
      // D2: never strand RUNNING on an Error.
      if (timedOut.get()) finish(jobItemId, null, TranscriptionErrors.TIME_LIMIT, emptyList())
      else finish(jobItemId, null, TranscriptionErrors.INTERNAL, emptyList())
    } finally {
      try {
        engines?.close()
      } catch (_: Exception) {
      } catch (_: Throwable) {
      }
    }
  }

  private fun finish(
    jobItemId: String,
    done: TranscriptionResult?,
    error: String?,
    missing: List<String>
  ) {
    synchronized(lock) {
      if (runningItem != jobItemId) return
      runningItem = null
      itemId = jobItemId
      result = done
      errorCode = error
      missingIds = missing
      if (done != null) {
        state = STATE_DONE
        progress = 100
      } else {
        state = STATE_ERROR
      }
    }
  }
}
