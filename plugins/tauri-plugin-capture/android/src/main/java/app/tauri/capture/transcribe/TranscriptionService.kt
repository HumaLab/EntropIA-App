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
 * are declared in the plugin manifest).
 *
 * D3: one job at a time without races. The plugin reserves atomically
 * ([TranscriptionController.tryReserve]) before the intent; the
 * service tracks its own [jobStartId] synchronously on the main
 * thread, so a second start while busy returns without touching the
 * held wake lock and without `stopSelf` (which would kill the running
 * job). The controller consumes the reservation in `start`.
 *
 * D4: the service always stops after the job ends. Every
 * `onStartCommand` records [latestStartId] (including `CANCEL`, which
 * never stops directly); the terminal release uses plain `stopSelf()`
 * once idle (never `stopSelf(oldId)`, which is a no-op after a later
 * `CANCEL`), and only while still owning the service.
 *
 * D1: Android 15+ caps `mediaProcessing` at 6 h/day and calls
 * `onTimeout(startId, fgsType)` (API 34 `dataSync` calls
 * `onTimeout(startId)`); both cancel the job (which then ends as
 * `time_limit`) and stop the service promptly, or the system crashes
 * the app (`ForegroundServiceDidNotStopInTimeException`).
 *
 * Ongoing notification in Spanish/English with progress and a Cancel
 * action; a partial wake lock is held for the whole job, never
 * overwritten while held, and released in `finally`/`onDestroy`.
 */
class TranscriptionService : Service() {

  private var wakeLock: PowerManager.WakeLock? = null
  @Volatile private var worker: Thread? = null
  @Volatile private var notifyLang: String? = null

  /** Start id owning the current job (0 = none). Guarded by `this`. */
  private var jobStartId: Int = 0

  /** Latest start id seen (every action). Guarded by `this`. */
  private var latestStartId: Int = 0

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    synchronized(this) { latestStartId = startId }
    when (intent?.action) {
      ACTION_CANCEL -> {
        // D4: never stop here: this CANCEL becomes the latest start
        // id, so a later stopSelf(oldId) would be a no-op. The
        // terminal release stops once idle.
        try {
          TranscriptionController.requestCancel()
        } catch (_: Throwable) {
        }
        return START_NOT_STICKY
      }
      else -> {
        val itemId = intent?.getStringExtra(EXTRA_ITEM_ID)
        val audioPath = intent?.getStringExtra(EXTRA_AUDIO_PATH)
        val diarize = intent?.getBooleanExtra(EXTRA_DIARIZE, false) == true
        notifyLang = intent?.getStringExtra(EXTRA_LANG)?.takeIf { it == "es" || it == "en" }
        if (itemId.isNullOrEmpty() || audioPath.isNullOrEmpty()) {
          // D5: invalid extras never belong to a reservation: stop
          // only when nothing runs, never a running job.
          val busy = try {
            TranscriptionController.isBusy()
          } catch (_: Throwable) {
            false
          }
          val owned = synchronized(this) { jobStartId != 0 }
          if (busy || owned) return START_NOT_STICKY
          try {
            stopSelf(startId)
          } catch (_: Throwable) {
          }
          return START_NOT_STICKY
        }
        // D3: synchronous ownership claim (main thread): a second
        // start while busy returns without touching the wake lock
        // and without stopSelf (which would kill the running job).
        val second = synchronized(this) {
          if (jobStartId != 0) true
          else {
            val busy = try {
              TranscriptionController.isBusy()
            } catch (_: Throwable) {
              false
            }
            if (busy) true
            else {
              jobStartId = startId
              false
            }
          }
        }
        if (second) return START_NOT_STICKY
        startJob(startId, itemId, audioPath, diarize)
        return START_STICKY
      }
    }
  }

  /**
   * D1: 6 h/day `mediaProcessing` cap (API 35+). Cancels the owned job
   * (it ends as `time_limit`) and stops promptly.
   */
  override fun onTimeout(startId: Int, fgsType: Int) {
    handleTimeout(startId)
  }

  /**
   * D1: `dataSync` timeout (API 34 path). Same contract as
   * [onTimeout].
   */
  override fun onTimeout(startId: Int) {
    handleTimeout(startId)
  }

  private fun handleTimeout(timeoutStartId: Int) {
    try {
      val owner = synchronized(this) {
        jobStartId != 0 && (timeoutStartId == jobStartId || timeoutStartId == latestStartId)
      }
      if (!owner) return
      try {
        TranscriptionController.requestTimeout()
      } catch (_: Throwable) {
      }
      try {
        stopSelf()
      } catch (_: Throwable) {
      }
    } catch (_: Throwable) {
    }
  }

  override fun onDestroy() {
    try {
      wakeLock?.let { lock ->
        try {
          if (lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
      }
    } catch (_: Throwable) {
    } finally {
      wakeLock = null
    }
    try {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } catch (_: Throwable) {
    }
    super.onDestroy()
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
      clearOwner(startId)
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      try {
        stopSelf(startId)
      } catch (_: Throwable) {
      }
      return
    } catch (_: Throwable) {
      clearOwner(startId)
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      try {
        stopSelf(startId)
      } catch (_: Throwable) {
      }
      return
    }
    // D3: never overwrite a held lock (a second start cannot reach
    // here while owned, but a stale lock from a kill must not leak).
    try {
      val held = try {
        val cur = wakeLock
        cur != null && try {
          cur.isHeld
        } catch (_: Throwable) {
          false
        }
      } catch (_: Throwable) {
        false
      }
      if (!held) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
          try {
            acquire(4 * 60 * 60 * 1000L)
          } catch (_: Throwable) {
          }
        }
      }
    } catch (_: Throwable) {
      // Keep a null lock rather than failing the job.
    }
    val store = try {
      ModelStore(File(context.noBackupFilesDir, "models"))
    } catch (e: Exception) {
      Logger.error("transcription store failed: ${e.message}")
      clearOwner(startId)
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      releaseForeground(startId)
      return
    } catch (_: Throwable) {
      clearOwner(startId)
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      releaseForeground(startId)
      return
    }
    val cacheDir = try {
      File(context.cacheDir, "transcription").apply { mkdirs() }
    } catch (_: Exception) {
      context.cacheDir
    } catch (_: Throwable) {
      context.cacheDir
    }
    // D5: a process kill leaves pcm32f bytes behind (~230 MB/h);
    // sweep files older than this job before it writes its own.
    try {
      sweepStaleTranscriptionCache(cacheDir, System.currentTimeMillis())
    } catch (_: Throwable) {
    }
    worker = Thread({
      try {
        val refused = try {
          TranscriptionController.start(itemId, audioFile, diarize, cacheDir, store)
        } catch (_: OutOfMemoryError) {
          Logger.error("transcription start failed: out of memory")
          return@Thread
        } catch (_: Throwable) {
          Logger.error("transcription start failed")
          return@Thread
        }
        if (refused != null) {
          Logger.error("transcription refused: $refused")
          return@Thread
        }
        var lastShown = -1
        while (true) {
          val busy = try {
            TranscriptionController.isBusy()
          } catch (_: Throwable) {
            false
          }
          if (!busy) break
          val snap = try {
            TranscriptionController.snapshot()
          } catch (_: Throwable) {
            null
          }
          if (snap != null && snap.progress != lastShown) {
            lastShown = snap.progress
            try {
              notifyProgress(context, snap.progress, snap.phase ?: TranscriptionPhases.DECODING)
            } catch (_: Throwable) {
            }
          }
          try {
            Thread.sleep(500L)
          } catch (_: InterruptedException) {
            break
          } catch (_: Throwable) {
            break
          }
        }
        val done = try {
          TranscriptionController.snapshot()
        } catch (_: Throwable) {
          null
        }
        if (done != null) {
          try {
            notifyProgress(context, done.progress, done.phase ?: TranscriptionPhases.DECODING)
          } catch (_: Throwable) {
          }
        }
      } catch (e: Exception) {
        Logger.error("transcription job failed: ${e.message}")
      } catch (_: OutOfMemoryError) {
        Logger.error("transcription job failed: out of memory")
      } catch (_: Throwable) {
        Logger.error("transcription job failed")
      } finally {
        try {
          worker = null
        } catch (_: Throwable) {
        }
        releaseForeground(startId)
      }
    }, "transcription-service").apply { isDaemon = true; start() }
  }

  private fun clearOwner(myStartId: Int) {
    synchronized(this) {
      if (jobStartId == myStartId) jobStartId = 0
    }
  }

  /**
   * D4: terminal stop. Only the owning job releases the lock and
   * stops, and only once idle (`shouldStopAfterJob`); the stop uses
   * plain `stopSelf()` so a `CANCEL` that became the latest start id
   * cannot strand an idle service.
   */
  private fun releaseForeground(myStartId: Int) {
    val mine = synchronized(this) { jobStartId == myStartId && myStartId != 0 }
    if (!mine) return
    try {
      wakeLock?.let { lock ->
        try {
          if (lock.isHeld) lock.release()
        } catch (_: Throwable) {
        }
      }
    } catch (_: Throwable) {
    } finally {
      wakeLock = null
    }
    try {
      stopForeground(STOP_FOREGROUND_REMOVE)
    } catch (_: Throwable) {
    }
    val busy = try {
      TranscriptionController.isBusy()
    } catch (_: Throwable) {
      false
    }
    // Re-check ownership under the lock with the fresh busy read, so
    // a start racing the terminal release cannot be killed: either it
    // claimed first (not mine -> skip) or it waits and restarts clean.
    val (stillMine, stillIdle) = synchronized(this) {
      Pair(jobStartId == myStartId && myStartId != 0, busy)
    }
    if (shouldStopAfterJob(controllerBusy = stillIdle, stillOwner = stillMine)) {
      try {
        stopSelf()
      } catch (_: Throwable) {
      }
    }
    synchronized(this) {
      if (jobStartId == myStartId) jobStartId = 0
    }
  }

  private fun notifyProgress(context: Context, progress: Int, phase: String) {
    try {
      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      manager.notify(NOTIFICATION_ID, buildNotification(context, progress, phase))
    } catch (_: Exception) {
    } catch (_: Throwable) {
    }
  }

  private fun inEnglish(): Boolean {
    return try {
      (notifyLang ?: Locale.getDefault().language) == "en"
    } catch (_: Exception) {
      false
    } catch (_: Throwable) {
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
    } catch (_: Throwable) {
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
