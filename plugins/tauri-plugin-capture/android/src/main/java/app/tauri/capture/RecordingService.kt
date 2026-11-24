package app.tauri.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.tauri.Logger
import java.io.File

internal data class FinishedRecording(
  val path: String,
  val elapsedMs: Long,
  val sizeBytes: Long,
  /** Audio duration counting ADTS frames (1024 samples each). */
  val durationMs: Long
)

internal data class StatusSnapshot(
  val state: String,
  val path: String?,
  val elapsedMs: Long,
  val sizeBytes: Long,
  val error: String?,
  val resumeOriginalPath: String? = null,
  /** Sticky S5a reason (`low_space`) kept after a space-triggered stop. */
  val stopReason: String? = null,
  /** Free bytes on the recordings volume, -1 when unknown. */
  val freeBytes: Long = -1L,
  /** Estimated recording minutes left, -1 when unknown. */
  val estimatedMinutesLeft: Long = -1L
)

/** Outcome of stopping: the finished file (if any) plus a Spanish error. */
internal data class StopOutcome(
  val finished: FinishedRecording?,
  val error: String?
)

/** A resume in progress: the service records [segmentPath], joined on stop. */
internal data class PendingResume(
  val originalPath: String,
  val joinMs: Long,
  val segmentPath: String
)

/**
 * Owns the MediaRecorder, the wake lock and the recording clock.
 *
 * Lives in the app process, so both [RecordingService] (foreground state,
 * notification actions) and [CapturePlugin] (synchronous command results)
 * delegate to it. Every entry point is synchronized: the service runs on the
 * main thread while plugin commands arrive on background threads.
 */
internal object RecordingController {
  const val STATE_IDLE = "idle"
  const val STATE_RECORDING = "recording"
  const val STATE_PAUSED = "paused"
  const val STATE_ERROR = "error"

  const val CHANNEL_ID = "capture_recording"
  const val NOTIFICATION_ID = 1001
  /**
   * L1: the final low-space note lives on its own id so removing the
   * foreground notification never cancels it.
   */
  const val NOTIFICATION_LOW_SPACE_ID = 1002
  private const val WAKE_LOCK_TAG = "EntropIAApp:Recording"

  @Volatile var state: String = STATE_IDLE
  @Volatile var path: String? = null
  @Volatile var error: String? = null
  /** Last S5a stop reason, sticky in status until the next start. */
  @Volatile var lastStopReason: String? = null

  private var recorder: MediaRecorder? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var appContext: Context? = null
  private var startRealtimeMs: Long = 0L
  private var pausedAccumMs: Long = 0L
  private var pauseStartMs: Long = 0L
  private var pendingResume: PendingResume? = null
  private var sessionStartedAt: Long = 0L
  private var lastCheckpointMs: Long = 0L

  private const val CHECKPOINT_INTERVAL_MS = 10_000L

  private val tickHandler = Handler(Looper.getMainLooper())
  private val tick = object : Runnable {
    override fun run() {
      val ctx = appContext
      if (ctx != null && (state == STATE_RECORDING || state == STATE_PAUSED)) {
        // S5a L3: one StatFs read per tick, shared by the guard and the text.
        val free = StorageStat.freeBytes(ctx.filesDir)
        // S5a: low space stops here, through the clean user-stop path.
        if (checkStorageAndStopIfLow(ctx, free)) return
        notify(ctx, buildNotification(ctx, free))
        checkpointSession()
        tickHandler.postDelayed(this, 1000)
      }
    }
  }

  /**
   * S5a tick guard: when free space drops below [StorageGuard.STOP_MARGIN_BYTES],
   * stop cleanly through the user-stop path (valid ADTS file, finished session
   * with a `low_space` marker) and keep the reason sticky for status polls.
   * Returns true when it stopped.
   *
   * L2: the scan/truncate runs on the main looper here, exactly like the
   * existing user stop from the notification action (ACTION_STOP arrives on
   * the main thread too); there is no worker/executor pattern for stops to
   * reuse, so this keeps the same thread as a user stop.
   */
  @Synchronized
  fun checkStorageAndStopIfLow(
    context: Context,
    freeBytes: Long = StorageStat.freeBytes(context.filesDir)
  ): Boolean {
    if (state != STATE_RECORDING && state != STATE_PAUSED) return false
    if (!StorageGuard.shouldStop(freeBytes)) return false
    stop(context, null, StorageGuard.STOP_REASON_LOW_SPACE)
    notifyLowSpaceStopped(context)
    return true
  }

  /** Refreshes the session sidecar about every 10 s while recording. */
  @Synchronized
  private fun checkpointSession() {
    val current = path ?: return
    if (state != STATE_RECORDING && state != STATE_PAUSED) return
    val now = SystemClock.elapsedRealtime()
    if (now - lastCheckpointMs < CHECKPOINT_INTERVAL_MS) return
    lastCheckpointMs = now
    val sidecarState = if (state == STATE_PAUSED) {
      SessionStore.STATE_PAUSED
    } else {
      SessionStore.STATE_RECORDING
    }
    SessionStore.write(
      RecordingSession(
        path = current,
        startedAt = sessionStartedAt,
        state = sidecarState,
        elapsedMs = elapsedMs()
      )
    )
  }

  @Synchronized
  fun elapsedMs(): Long {
    if (state != STATE_RECORDING && state != STATE_PAUSED) return 0L
    val now = SystemClock.elapsedRealtime()
    val frozen = if (state == STATE_PAUSED) pauseStartMs - now else 0L
    return (now - startRealtimeMs - pausedAccumMs + frozen).coerceAtLeast(0L)
  }

  /**
   * Live input level for the recording meter (T5, S2e): the maximum
   * amplitude since the last call (0-32767), 0 while paused or idle.
   * Never throws: a dead recorder simply reads 0.
   */
  @Synchronized
  fun maxAmplitude(): Int {
    return try {
      recorder?.maxAmplitude ?: 0
    } catch (_: Exception) {
      0
    }
  }

  @Synchronized
  fun sizeBytes(): Long {
    val p = path ?: return 0L
    return try {
      File(p).length().coerceAtLeast(0L)
    } catch (_: Exception) {
      0L
    }
  }

  /**
   * Starts recording into [outputPath]. Returns null on success, or an error
   * message in Spanish. Called from [RecordingService.onStartCommand].
   *
   * When [resumeOriginal] is set, [outputPath] is a temporary segment that is
   * appended to the original file on stop (byte concatenation of whole ADTS
   * frames stays valid ADTS); [resumeJoinMs] is the recovered duration of
   * the original at the join point.
   */
  @Synchronized
  fun start(
    service: Service,
    outputPath: String,
    resumeOriginal: String? = null,
    resumeJoinMs: Long = 0L
  ): String? {
    if (state == STATE_RECORDING || state == STATE_PAUSED) return null
    resetLocked()
    val context = service.applicationContext
    // A fresh start clears any stale final note from a previous stop.
    notificationManager(context).cancel(NOTIFICATION_LOW_SPACE_ID)
    appContext = context
    path = outputPath
    startRealtimeMs = SystemClock.elapsedRealtime()
    pausedAccumMs = 0L
    pauseStartMs = 0L
    // Claim the foreground state before the blocking MediaRecorder setup:
    // the system kills the app when a startForegroundService() call is not
    // followed by startForeground() in time.
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        service.startForeground(
          NOTIFICATION_ID,
          buildNotification(context),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        )
      } else {
        @Suppress("DEPRECATION")
        service.startForeground(NOTIFICATION_ID, buildNotification(context))
      }
    } catch (e: Exception) {
      Logger.error("startForeground failed: ${e.message}")
      stopLocked(context, service)
      state = STATE_ERROR
      error = "No se pudo mostrar la notificación de grabación"
      return error
    }
    // S5a: refuse before touching the recorder when the margin is gone.
    // The foreground state is already claimed above, so the service
    // contract holds while this reports through the error status.
    if (!StorageGuard.canStart(StorageStat.freeBytes(context.filesDir))) {
      stopLocked(context, service)
      state = STATE_ERROR
      error = "No hay espacio suficiente para grabar"
      return error
    }
    val parent = File(outputPath).parentFile
    try {
      parent?.mkdirs()
      val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(context)
      } else {
        @Suppress("DEPRECATION")
        MediaRecorder()
      }
      mr.setAudioSource(MediaRecorder.AudioSource.MIC)
      mr.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
      mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
      mr.setAudioSamplingRate(48_000)
      mr.setAudioChannels(1)
      mr.setAudioEncodingBitRate(128_000)
      mr.setOutputFile(outputPath)
      // Async failures (storage full, microphone taken by a phone call)
      // never surface through prepare()/start(): without these listeners
      // the state would stay "recording" forever behind a dead recorder.
      mr.setOnErrorListener { _, _, _ ->
        failAsync(service, "Se interrumpió la grabación")
      }
      mr.setOnInfoListener { _, what, _ ->
        if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED ||
          what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED
        ) {
          failAsync(service, "Se alcanzó el límite de tamaño o duración")
        }
      }
      mr.prepare()
      mr.start()
      recorder = mr
    } catch (e: Exception) {
      Logger.error("Recording start failed: ${e.message}")
      stopLocked(context, service)
      state = STATE_ERROR
      error = "No se pudo iniciar la grabación"
      deleteEmptyOutput(outputPath)
      return error
    }
    try {
      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
      lock.setReferenceCounted(false)
      lock.acquire()
      wakeLock = lock
    } catch (e: Exception) {
      Logger.error("Wake lock acquire failed: ${e.message}")
    }
    state = STATE_RECORDING
    sessionStartedAt = System.currentTimeMillis()
    lastCheckpointMs = SystemClock.elapsedRealtime()
    if (resumeOriginal != null) {
      pendingResume = PendingResume(resumeOriginal, resumeJoinMs, outputPath)
    }
    SessionStore.write(
      RecordingSession(
        path = outputPath,
        startedAt = sessionStartedAt,
        state = SessionStore.STATE_RECORDING,
        elapsedMs = 0L
      )
    )
    appContext?.let { notify(it, buildNotification(it)) }
    tickHandler.removeCallbacks(tick)
    tickHandler.postDelayed(tick, 1000)
    return null
  }

  /**
   * Pauses the ongoing recording. Returns null on success (idempotent), or an
   * error message in Spanish.
   */
  @Synchronized
  fun pause(): String? {
    if (state == STATE_PAUSED) return null
    if (state != STATE_RECORDING) return "No hay grabación activa"
    return try {
      recorder?.pause()
      pauseStartMs = SystemClock.elapsedRealtime()
      state = STATE_PAUSED
      updateSessionState(SessionStore.STATE_PAUSED)
      appContext?.let { notify(it, buildNotification(it)) }
      null
    } catch (e: Exception) {
      Logger.error("Recording pause failed: ${e.message}")
      "No se pudo pausar la grabación"
    }
  }

  /**
   * Resumes a paused recording. Returns null on success (idempotent), or an
   * error message in Spanish.
   */
  @Synchronized
  fun resume(): String? {
    if (state == STATE_RECORDING) return null
    if (state != STATE_PAUSED) return "No hay grabación en pausa"
    // S5a: resuming with the margin gone is a refusal, the pause is kept.
    val ctx = appContext
    if (ctx != null && !StorageGuard.canStart(StorageStat.freeBytes(ctx.filesDir))) {
      return "No hay espacio suficiente para continuar la grabación"
    }
    return try {
      recorder?.resume()
      pausedAccumMs += SystemClock.elapsedRealtime() - pauseStartMs
      pauseStartMs = 0L
      state = STATE_RECORDING
      updateSessionState(SessionStore.STATE_RECORDING)
      appContext?.let { notify(it, buildNotification(it)) }
      tickHandler.removeCallbacks(tick)
      tickHandler.postDelayed(tick, 1000)
      null
    } catch (e: Exception) {
      Logger.error("Recording resume failed: ${e.message}")
      "No se pudo reanudar la grabación"
    }
  }

  /**
   * Stops the recording. Returns the finished file plus a Spanish error when
   * `MediaRecorder.stop()` itself failed (R3-stop-failure-as-success: a
   * throwing stop is reported to the UI instead of looking like success).
   * Valid frames are always kept: the file is truncated at the last complete
   * frame, and a 0-byte or frame-less output is deleted. Returns null
   * `finished` when there is nothing to stop.
   *
   * When a resume is pending, the stopped segment is truncated the same way
   * and its complete frames are appended to the original file; the join
   * point ([PendingResume.joinMs]) is recorded in the sidecar as a «corte»
   * marker, and the temporary segment is deleted.
   */
  @Synchronized
  fun stop(context: Context, service: Service?, stopReason: String? = null): StopOutcome {
    if (state != STATE_RECORDING && state != STATE_PAUSED) {
      // A repeated stop never replays the previous file.
      return StopOutcome(null, "No hay grabación activa")
    }
    // Elapsed before tearing down: stop() freezes the clock.
    val elapsed = elapsedMs()
    val currentPath = path
    val resume = pendingResume
    var stopFailed = false
    try {
      recorder?.stop()
    } catch (e: RuntimeException) {
      Logger.error("MediaRecorder.stop failed: ${e.message}")
      stopFailed = true
    } catch (e: Exception) {
      Logger.error("Recording stop failed: ${e.message}")
      stopFailed = true
    }
    stopLocked(context, service)
    pendingResume = null
    // A normal stop clears a previous sticky reason; a space stop sets it.
    lastStopReason = stopReason
    if (service == null) {
      // Called without a service instance (e.g. from the plugin command):
      // the recorder is already stopped above, so tear down the service
      // instead of only cancelling the notification.
      try {
        context.stopService(Intent(context, RecordingService::class.java))
      } catch (e: Exception) {
        Logger.error("stopService failed: ${e.message}")
      }
    }
    if (currentPath == null) {
      return StopOutcome(null, stopErrorMessage(stopFailed, null, 0L))
    }
    if (resume != null && currentPath == resume.segmentPath) {
      return finishResumeStop(currentPath, resume, elapsed, stopFailed, stopReason)
    }
    val scan = AdtsRecovery.truncateFile(File(currentPath))
    if (scan.frames == 0) {
      deleteOutputAndSession(currentPath)
      val error = stopErrorMessage(stopFailed, null, 0L)
        ?: "No se pudo guardar la grabación: no quedó audio válido"
      return StopOutcome(null, error)
    }
    val size = fileLength(currentPath)
    val finished = FinishedRecording(
      path = currentPath,
      elapsedMs = elapsed,
      sizeBytes = size,
      durationMs = scan.durationMs
    )
    // S5a: the low-space stop leaves its marker on the finished session.
    val stopMarkers = if (stopReason != null) {
      listOf(RecordingMarker(scan.durationMs, stopReason))
    } else {
      emptyList()
    }
    SessionStore.write(
      RecordingSession(
        path = currentPath,
        startedAt = sessionStartedAt,
        state = SessionStore.STATE_FINISHED,
        elapsedMs = elapsed,
        durationMs = scan.durationMs,
        discardedBytes = scan.discardedBytes,
        frames = scan.frames,
        markers = stopMarkers
      )
    )
    return StopOutcome(finished, stopErrorMessage(stopFailed, currentPath, scan.durationMs))
  }

  /** Joins a resumed segment into its original file after stopping. */
  private fun finishResumeStop(
    segmentPath: String,
    resume: PendingResume,
    segmentElapsed: Long,
    stopFailed: Boolean,
    stopReason: String? = null
  ): StopOutcome {
    val segmentScan = AdtsRecovery.truncateFile(File(segmentPath))
    SessionStore.delete(segmentPath)
    if (segmentScan.frames == 0) {
      deleteQuietly(segmentPath)
      // The original was already truncated when the resume started: it
      // stays interrupted so the user can try continuing again.
      return StopOutcome(
        null,
        "El tramo nuevo no tiene audio válido; se conservó lo recuperado"
      )
    }
    val original = File(resume.originalPath)
    AdtsRecovery.appendValidFrames(original, File(segmentPath), segmentScan.validBytes)
    deleteQuietly(segmentPath)
    val joinedDurationMs = resume.joinMs + segmentScan.durationMs
    val size = fileLength(resume.originalPath)
    val finished = FinishedRecording(
      path = resume.originalPath,
      elapsedMs = resume.joinMs + segmentElapsed,
      sizeBytes = size,
      durationMs = joinedDurationMs
    )
    val previous = SessionStore.read(resume.originalPath)
    val markers = previous?.markers.orEmpty() + RecordingMarker(resume.joinMs, "corte") +
      (if (stopReason != null) listOf(RecordingMarker(joinedDurationMs, stopReason)) else emptyList())
    SessionStore.write(
      RecordingSession(
        path = resume.originalPath,
        startedAt = previous?.startedAt ?: sessionStartedAt,
        state = SessionStore.STATE_FINISHED,
        elapsedMs = finished.elapsedMs,
        durationMs = joinedDurationMs,
        discardedBytes = (previous?.discardedBytes ?: 0L),
        frames = (previous?.frames ?: 0) + segmentScan.frames,
        markers = markers
      )
    )
    val error = stopErrorMessage(stopFailed, resume.originalPath, joinedDurationMs)
    return StopOutcome(finished, error)
  }

  private fun stopErrorMessage(stopFailed: Boolean, keptPath: String?, keptMs: Long): String? {
    if (!stopFailed) return null
    if (keptPath == null) return "No se pudo cerrar la grabación"
    return "No se pudo cerrar la grabación; se recuperaron ${formatElapsed(keptMs)} de audio"
  }

  private fun fileLength(outputPath: String): Long {
    return try {
      File(outputPath).length().coerceAtLeast(0L)
    } catch (_: Exception) {
      0L
    }
  }

  private fun deleteQuietly(outputPath: String) {
    try {
      File(outputPath).delete()
    } catch (e: Exception) {
      Logger.error("Could not delete file: ${e.message}")
    }
  }

  private fun deleteOutputAndSession(outputPath: String) {
    deleteQuietly(outputPath)
    SessionStore.delete(outputPath)
  }

  private fun updateSessionState(sidecarState: String) {
    val current = path ?: return
    SessionStore.write(
      RecordingSession(
        path = current,
        startedAt = sessionStartedAt,
        state = sidecarState,
        elapsedMs = elapsedMs()
      )
    )
    lastCheckpointMs = SystemClock.elapsedRealtime()
  }

  private fun deleteEmptyOutput(outputPath: String) {
    // A failed start leaves no recoverable audio when nothing was written.
    try {
      val file = File(outputPath)
      if (file.exists() && file.length() == 0L) {
        file.delete()
      }
    } catch (e: Exception) {
      Logger.error("Could not delete empty output file: ${e.message}")
    }
  }

  @Synchronized
  fun status(): StatusSnapshot {
    // Unknown room stays -1 so the plugin can omit it (null); guards
    // keep using the fail-open StorageStat.freeBytes instead.
    val free = appContext?.let { StorageStat.freeBytesOrNull(it.filesDir) } ?: -1L
    return StatusSnapshot(
      state = state,
      path = path,
      elapsedMs = elapsedMs(),
      sizeBytes = sizeBytes(),
      error = error,
      resumeOriginalPath = pendingResume?.originalPath,
      stopReason = lastStopReason,
      freeBytes = free,
      estimatedMinutesLeft = if (free < 0L) -1L else StorageGuard.minutesLeft(free)
    )
  }

  /**
   * Async recorder failure (error listener, or max size/duration info):
   * stop the recorder but keep the file for recovery, release the wake
   * lock, report the error in Spanish, update the notification and stop
   * the service. The next start clears the error.
   */
  private fun failAsync(service: Service, message: String) {
    val context = appContext ?: service.applicationContext
    synchronized(this) {
      if (state != STATE_RECORDING && state != STATE_PAUSED) return
      try {
        recorder?.stop()
      } catch (_: Exception) {
      }
      releaseRecorderLocked()
      try {
        wakeLock?.let { if (it.isHeld) it.release() }
      } catch (_: Exception) {
      }
      wakeLock = null
      state = STATE_ERROR
      error = message
      // The file is kept, truncated at the last complete frame right away,
      // and the session is marked interrupted so the UI can offer «Continuar».
      // `path` stays set for the status line.
      val failedPath = path
      if (failedPath != null) {
        val scan = AdtsRecovery.truncateFile(File(failedPath))
        if (scan.frames == 0) {
          deleteOutputAndSession(failedPath)
          path = null
        } else {
          SessionStore.write(
            RecordingSession(
              path = failedPath,
              startedAt = sessionStartedAt,
              state = SessionStore.STATE_INTERRUPTED,
              elapsedMs = elapsedMs(),
              durationMs = scan.durationMs,
              discardedBytes = scan.discardedBytes,
              frames = scan.frames
            )
          )
        }
      }
      tickHandler.removeCallbacks(tick)
      try {
        notify(context, buildNotification(context))
      } catch (_: Exception) {
      }
    }
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
      } else {
        @Suppress("DEPRECATION")
        service.stopForeground(true)
      }
    } catch (_: Exception) {
    }
    try {
      service.stopSelf()
    } catch (_: Exception) {
    }
  }

  @Synchronized
  fun resetError() {
    // B1: a start command always clears the sticky S5a reason first, so a
    // fresh start polling idle never replays the previous low-space stop.
    lastStopReason = null
    if (state == STATE_ERROR) {
      state = STATE_IDLE
      error = null
      path = null
    }
  }

  private fun stopLocked(context: Context, service: Service?) {
    tickHandler.removeCallbacks(tick)
    releaseRecorderLocked()
    try {
      wakeLock?.let { if (it.isHeld) it.release() }
    } catch (e: Exception) {
      Logger.error("Wake lock release failed: ${e.message}")
    }
    wakeLock = null
    state = STATE_IDLE
    error = null
    path = null
    startRealtimeMs = 0L
    pausedAccumMs = 0L
    pauseStartMs = 0L
    if (service != null) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
      } else {
        @Suppress("DEPRECATION")
        service.stopForeground(true)
      }
    } else {
      notificationManager(context).cancel(NOTIFICATION_ID)
    }
  }

  private fun releaseRecorderLocked() {
    try {
      recorder?.reset()
    } catch (_: Exception) {
    }
    try {
      recorder?.release()
    } catch (_: Exception) {
    }
    recorder = null
  }

  private fun resetLocked() {
    lastStopReason = null
    releaseRecorderLocked()
    try {
      wakeLock?.let { if (it.isHeld) it.release() }
    } catch (_: Exception) {
    }
    wakeLock = null
    state = STATE_IDLE
    error = null
    path = null
    pendingResume = null
    startRealtimeMs = 0L
    pausedAccumMs = 0L
    pauseStartMs = 0L
    tickHandler.removeCallbacks(tick)
  }

  private fun notificationManager(context: Context): NotificationManager {
    return context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
  }

  fun createChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val channel = NotificationChannel(
      CHANNEL_ID,
      "Grabación",
      NotificationManager.IMPORTANCE_LOW
    )
    channel.description = "Muestra el estado de la grabación en curso"
    notificationManager(context).createNotificationChannel(channel)
  }

  fun formatElapsed(ms: Long): String {
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d:%02d".format(hours, minutes, seconds)
  }

  fun buildNotification(
    context: Context,
    freeBytes: Long = StorageStat.freeBytes(context.filesDir)
  ): Notification {
    createChannel(context)
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
    val contentIntent = launch?.let {
      PendingIntent.getActivity(
        context,
        0,
        it,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      )
    }
    val stopIntent = Intent(context, RecordingService::class.java)
      .setAction(RecordingService.ACTION_STOP)
    val stopPending = PendingIntent.getService(
      context,
      1,
      stopIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val paused = state == STATE_PAUSED
    val errored = state == STATE_ERROR
    val title = when {
      errored -> "Error de grabación"
      paused -> "Grabación en pausa"
      else -> "Grabación en curso"
    }
    val base = when {
      errored -> error ?: "Se interrumpió la grabación"
      paused -> "En pausa ${formatElapsed(elapsedMs())}"
      else -> "Grabando ${formatElapsed(elapsedMs())}"
    }
    // S5a: while recording with little room left, the ongoing text warns.
    val text = if (!errored) base + lowSpaceSuffix(freeBytes) else base
    val builder = NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText(text)
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(contentIntent)
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Detener", stopPending)
    return builder.build()
  }

  /** S5a remaining-time suffix for the ongoing text, empty with room. */
  private fun lowSpaceSuffix(freeBytes: Long): String {
    val minutes = StorageGuard.minutesLeft(freeBytes)
    return if (minutes < StorageGuard.LOW_SPACE_WARNING_MINUTES) {
      " · Quedan ~$minutes min de espacio"
    } else {
      ""
    }
  }

  /** S5a final note after a space-triggered stop (the foreground one is gone). */
  private fun notifyLowSpaceStopped(context: Context) {
    createChannel(context)
    val stopped = NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle("Grabación detenida")
      .setContentText("Se detuvo la grabación por falta de espacio")
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setAutoCancel(true)
      .build()
    notify(context, stopped, NOTIFICATION_LOW_SPACE_ID)
  }

  private fun notify(
    context: Context,
    notification: Notification,
    id: Int = NOTIFICATION_ID
  ) {
    try {
      notificationManager(context).notify(id, notification)
    } catch (e: Exception) {
      Logger.error("Notification update failed: ${e.message}")
    }
  }
}

/**
 * Foreground service that keeps the interview recording alive with the
 * screen off. The [RecordingController] owns the MediaRecorder; this service
 * exists to hold the foreground state, the microphone service type and the
 * ongoing notification with a "Detener" action.
 */
class RecordingService : Service() {
  companion object {
    const val ACTION_START = "app.tauri.capture.action.START"
    const val ACTION_STOP = "app.tauri.capture.action.STOP"
    const val EXTRA_OUTPUT_PATH = "outputPath"
    const val EXTRA_RESUME_ORIGINAL = "resumeOriginal"
    const val EXTRA_RESUME_JOIN_MS = "resumeJoinMs"
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    RecordingController.createChannel(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_START -> {
        val outputPath = intent.getStringExtra(EXTRA_OUTPUT_PATH)
        if (outputPath == null) {
          // Satisfy the foreground-service contract before stopping: on
          // Android 12+ a startForegroundService() call that is never
          // followed by startForeground() can crash the app.
          try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
              startForeground(
                RecordingController.NOTIFICATION_ID,
                RecordingController.buildNotification(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
              )
            } else {
              @Suppress("DEPRECATION")
              startForeground(
                RecordingController.NOTIFICATION_ID,
                RecordingController.buildNotification(this)
              )
            }
          } catch (_: Exception) {
          }
          stopSelf()
        } else {
          val resumeOriginal = intent.getStringExtra(EXTRA_RESUME_ORIGINAL)
          val resumeJoinMs = intent.getLongExtra(EXTRA_RESUME_JOIN_MS, 0L)
          val failure = RecordingController.start(this, outputPath, resumeOriginal, resumeJoinMs)
          if (failure != null) stopSelf()
        }
      }
      ACTION_STOP -> {
        RecordingController.stop(this, this)
        stopSelf()
      }
      else -> {
        // Restarted by the system without an intent: nothing to resume.
        if (RecordingController.state == RecordingController.STATE_IDLE) stopSelf()
      }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    // The system kills the service (task removed, resources): stop the
    // recorder cleanly and keep the file, so a later recovery pass can
    // truncate it at the last complete frame.
    try {
      RecordingController.stop(this, this)
    } finally {
      super.onDestroy()
    }
  }
}
