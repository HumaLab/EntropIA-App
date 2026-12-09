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
  @Volatile private var runningItem: String? = null

  fun snapshot(): Snapshot = Snapshot(state, itemId, progress, phase, result, errorCode, missingIds.toList())

  fun isBusy(): Boolean = synchronized(lock) { state == STATE_RUNNING }

  fun requestCancel() {
    cancelled.set(true)
  }

  /**
   * Starts one job (only when idle/done/error). Returns null on
   * success, else a stable code: `busy`, or
   * `models_missing:<id>,…` listing the missing installs.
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
      val want = transcriptionModelIds(diarize)
      val missing = want.filter { id ->
        try {
          store.activeSpec(id) == null
        } catch (_: Exception) {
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
      engines = TranscriptionEngines.load(store, diarize)
      if (engines == null) {
        val want = transcriptionModelIds(diarize)
        val missing = want.filter { id ->
          try {
            store.activeSpec(id) == null
          } catch (_: Exception) {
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
      when (val out = job.run()) {
        is TranscriptionOutcome.Ok -> finish(jobItemId, out.result, null, emptyList())
        is TranscriptionOutcome.Err -> finish(jobItemId, null, out.code, out.missingModelIds)
      }
    } catch (_: OutOfMemoryError) {
      finish(jobItemId, null, TranscriptionErrors.OUT_OF_MEMORY, emptyList())
    } catch (_: Exception) {
      finish(jobItemId, null, TranscriptionErrors.INTERNAL, emptyList())
    } finally {
      try {
        engines?.close()
      } catch (_: Exception) {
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
