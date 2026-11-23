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
  val sizeBytes: Long
)

internal data class StatusSnapshot(
  val state: String,
  val path: String?,
  val elapsedMs: Long,
  val sizeBytes: Long,
  val error: String?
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
  private const val WAKE_LOCK_TAG = "EntropIAApp:Recording"

  @Volatile var state: String = STATE_IDLE
  @Volatile var path: String? = null
  @Volatile var error: String? = null

  private var recorder: MediaRecorder? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var appContext: Context? = null
  private var startRealtimeMs: Long = 0L
  private var pausedAccumMs: Long = 0L
  private var pauseStartMs: Long = 0L
  private var lastFinished: FinishedRecording? = null

  private val tickHandler = Handler(Looper.getMainLooper())
  private val tick = object : Runnable {
    override fun run() {
      val ctx = appContext
      if (ctx != null && (state == STATE_RECORDING || state == STATE_PAUSED)) {
        notify(ctx, buildNotification(ctx))
        tickHandler.postDelayed(this, 1000)
      }
    }
  }

  @Synchronized
  fun elapsedMs(): Long {
    if (state != STATE_RECORDING && state != STATE_PAUSED) return 0L
    val now = SystemClock.elapsedRealtime()
    val frozen = if (state == STATE_PAUSED) pauseStartMs - now else 0L
    return (now - startRealtimeMs - pausedAccumMs + frozen).coerceAtLeast(0L)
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
   */
  @Synchronized
  fun start(service: Service, outputPath: String): String? {
    if (state == STATE_RECORDING || state == STATE_PAUSED) return null
    resetLocked()
    val context = service.applicationContext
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
    return try {
      recorder?.resume()
      pausedAccumMs += SystemClock.elapsedRealtime() - pauseStartMs
      pauseStartMs = 0L
      state = STATE_RECORDING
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
   * Stops the recording. Returns the finished file, or null when there is
   * nothing to stop (a repeated stop never replays the previous file).
   */
  @Synchronized
  fun stop(context: Context, service: Service?): FinishedRecording? {
    if (state != STATE_RECORDING && state != STATE_PAUSED) {
      return null
    }
    // Elapsed before tearing down: stop() freezes the clock.
    val elapsed = elapsedMs()
    val currentPath = path
    try {
      recorder?.stop()
    } catch (e: RuntimeException) {
      Logger.error("MediaRecorder.stop failed (file kept): ${e.message}")
    } catch (e: Exception) {
      Logger.error("Recording stop failed: ${e.message}")
    }
    stopLocked(context, service)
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
    val size = if (currentPath != null) {
      try {
        File(currentPath).length().coerceAtLeast(0L)
      } catch (_: Exception) {
        0L
      }
    } else {
      0L
    }
    val finished = if (currentPath != null) {
      FinishedRecording(path = currentPath, elapsedMs = elapsed, sizeBytes = size)
    } else {
      null
    }
    if (finished != null) lastFinished = finished
    return finished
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
    return StatusSnapshot(
      state = state,
      path = path,
      elapsedMs = elapsedMs(),
      sizeBytes = sizeBytes(),
      error = error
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
      // The file is kept: a later pass can truncate it at the last
      // complete frame, so `path` stays set.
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
    releaseRecorderLocked()
    try {
      wakeLock?.let { if (it.isHeld) it.release() }
    } catch (_: Exception) {
    }
    wakeLock = null
    state = STATE_IDLE
    error = null
    path = null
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

  fun buildNotification(context: Context): Notification {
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
    val text = when {
      errored -> error ?: "Se interrumpió la grabación"
      paused -> "En pausa ${formatElapsed(elapsedMs())}"
      else -> "Grabando ${formatElapsed(elapsedMs())}"
    }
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

  private fun notify(context: Context, notification: Notification) {
    try {
      notificationManager(context).notify(NOTIFICATION_ID, notification)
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
          val failure = RecordingController.start(this, outputPath)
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
