package app.tauri.capture.transcribe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import app.tauri.Logger
import app.tauri.capture.ml.ModelStore
import java.io.File
import java.util.Locale

/**
 * T5 S6: foreground service so a long transcription survives
 * screen-off. `mediaProcessing` type on API 35+ and `dataSync` below
 * (the matching `FOREGROUND_SERVICE_*` permissions and this service
 * are declared in the plugin manifest). One job at a time: a second
 * start while busy stops itself and leaves the running job alone.
 *
 * Ongoing notification in Spanish/English with progress and a Cancel
 * action; a partial wake lock is held for the whole job and released
 * in `finally`.
 */
class TranscriptionService : Service() {

  private var wakeLock: PowerManager.WakeLock? = null
  @Volatile private var worker: Thread? = null
  @Volatile private var notifyLang: String? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_CANCEL -> {
        try {
          TranscriptionController.requestCancel()
        } catch (_: Exception) {
        }
        return START_NOT_STICKY
      }
      else -> {
        val itemId = intent?.getStringExtra(EXTRA_ITEM_ID)
        val audioPath = intent?.getStringExtra(EXTRA_AUDIO_PATH)
        val diarize = intent?.getBooleanExtra(EXTRA_DIARIZE, false) == true
        notifyLang = intent?.getStringExtra(EXTRA_LANG)?.takeIf { it == "es" || it == "en" }
        if (itemId.isNullOrEmpty() || audioPath.isNullOrEmpty()) {
          stopSelf(startId)
          return START_NOT_STICKY
        }
        if (TranscriptionController.isBusy()) {
          stopSelf(startId)
          return START_NOT_STICKY
        }
        startJob(startId, itemId, audioPath, diarize)
        return START_STICKY
      }
    }
  }

  private fun startJob(startId: Int, itemId: String, audioPath: String, diarize: Boolean) {
    val context = applicationContext
    val audioFile = File(audioPath)
    // Claim the foreground state before the slow model loads: the
    // system kills the app when a startForegroundService() call is not
    // followed by startForeground() in time.
    try {
      val type = if (Build.VERSION.SDK_INT >= 35) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
      } else {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(NOTIFICATION_ID, buildNotification(context, 0, TranscriptionPhases.DECODING), type)
      } else {
        @Suppress("DEPRECATION")
        startForeground(NOTIFICATION_ID, buildNotification(context, 0, TranscriptionPhases.DECODING))
      }
    } catch (e: Exception) {
      Logger.error("transcription startForeground failed: ${e.message}")
      stopSelf(startId)
      return
    }
    try {
      val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
        try {
          acquire(4 * 60 * 60 * 1000L)
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
      wakeLock = null
    }
    val store = try {
      ModelStore(File(context.noBackupFilesDir, "models"))
    } catch (e: Exception) {
      Logger.error("transcription store failed: ${e.message}")
      releaseForeground(startId)
      return
    }
    val cacheDir = try {
      File(context.cacheDir, "transcription").apply { mkdirs() }
    } catch (_: Exception) {
      context.cacheDir
    }
    worker = Thread({
      try {
        val refused = TranscriptionController.start(itemId, audioFile, diarize, cacheDir, store)
        if (refused != null) {
          Logger.error("transcription refused: $refused")
          return@Thread
        }
        var lastShown = -1
        while (TranscriptionController.isBusy()) {
          val snap = TranscriptionController.snapshot()
          if (snap.progress != lastShown) {
            lastShown = snap.progress
            try {
              notifyProgress(context, snap.progress, snap.phase ?: TranscriptionPhases.DECODING)
            } catch (_: Exception) {
            }
          }
          try {
            Thread.sleep(500L)
          } catch (_: InterruptedException) {
            break
          }
        }
        val done = TranscriptionController.snapshot()
        try {
          notifyProgress(context, done.progress, done.phase ?: TranscriptionPhases.DECODING)
        } catch (_: Exception) {
        }
      } catch (e: Exception) {
        Logger.error("transcription job failed: ${e.message}")
      } catch (_: OutOfMemoryError) {
        Logger.error("transcription job failed: out of memory")
      } finally {
        try {
          worker = null
        } catch (_: Exception) {
        }
        releaseForeground(startId)
      }
    }, "transcription-service").apply { isDaemon = true; start() }
  }

  private fun releaseForeground(startId: Int) {
    try {
      wakeLock?.let { lock ->
        try {
          if (lock.isHeld) lock.release()
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
    } finally {
      wakeLock = null
    }
    try {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } catch (_: Exception) {
    }
    try {
      stopSelf(startId)
    } catch (_: Exception) {
    }
  }

  private fun notifyProgress(context: Context, progress: Int, phase: String) {
    try {
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.notify(NOTIFICATION_ID, buildNotification(context, progress, phase))
    } catch (_: Exception) {
    }
  }

  private fun inEnglish(): Boolean {
    return try {
      (notifyLang ?: Locale.getDefault().language) == "en"
    } catch (_: Exception) {
      false
    }
  }

  private fun buildNotification(context: Context, progress: Int, phase: String): Notification {
    createChannel(context)
    val cancelIntent = Intent(context, TranscriptionService::class.java).setAction(ACTION_CANCEL)
    val cancelPending = PendingIntent.getService(
      context,
      2,
      cancelIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val english = inEnglish()
    val title = if (english) "Transcribing interview…" else "Transcribiendo entrevista…"
    val phaseText = when (phase) {
      TranscriptionPhases.DIARIZING -> if (english) "Separating speakers" else "Separando hablantes"
      TranscriptionPhases.TRANSCRIBING -> if (english) "Transcribing speech" else "Transcribiendo la voz"
      else -> if (english) "Decoding audio" else "Decodificando el audio"
    }
    val cancelLabel = if (english) "Cancel" else "Cancelar"
    return NotificationCompat.Builder(context, CHANNEL_ID)
      .setContentTitle(title)
      .setContentText("$phaseText · $progress%")
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setProgress(100, progress.coerceIn(0, 100), false)
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, cancelLabel, cancelPending)
      .build()
  }

  private fun createChannel(context: Context) {
    try {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      if (manager.getNotificationChannel(CHANNEL_ID) != null) return
      val english = inEnglish()
      val name = if (english) "Transcription" else "Transcripción"
      val channel = NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_LOW)
      manager.createNotificationChannel(channel)
    } catch (_: Exception) {
    }
  }

  companion object {
    const val CHANNEL_ID = "entropia_transcription"
    const val NOTIFICATION_ID = 1101
    private const val WAKE_LOCK_TAG = "EntropIAApp:Transcription"

    const val ACTION_START = "app.tauri.capture.transcribe.START"
    const val ACTION_CANCEL = "app.tauri.capture.transcribe.CANCEL"
    const val EXTRA_ITEM_ID = "itemId"
    const val EXTRA_AUDIO_PATH = "audioPath"
    const val EXTRA_DIARIZE = "diarize"
    const val EXTRA_LANG = "lang"
  }
}
