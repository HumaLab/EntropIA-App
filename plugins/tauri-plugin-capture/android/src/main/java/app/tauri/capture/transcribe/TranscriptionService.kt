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
 * screen-off. `mediaProcessing` on API 35+ and `dataSync` below
 * (the matching `FOREGROUND_SERVICE_*` permissions and this service
 * are declared in the plugin manifest).
 *
 * Ownership lives in [ServiceOwnership] (pure, see
 * `ServiceOwnershipTest` for the REG-001 interleavings):
 *
 * - D3: the plugin reserves atomically ([TranscriptionController.tryReserve])
 *   before the intent; the service claims synchronously on the main
 *   thread ([ServiceOwnership.claim]). Refusal is `busy || launching`,
 *   where `launching` covers the window between the claim and
 *   `controller.start` returning (during which `isBusy()` is still
 *   false). A start arriving while `!busy && !launching` takes over
 *   ownership; the old worker's release then skips. A refused start
 *   never touches [notifyLang], always frees the reservation, and
 *   stops (`stopSelf(startId)`) only while the service owns nothing.
 * - D4: every `onStartCommand` records its id
 *   ([ServiceOwnership.noteStart], including `CANCEL`); the terminal
 *   release ([ServiceOwnership.release]) clears the owner and, only
 *   while the controller is idle, stops by the latest id
 *   (`stopSelf(latest)`, never plain `stopSelf()`), so a newer queued
 *   start survives.
 * - D1: Android 15+ caps `mediaProcessing` at 6 h/day and calls
 *   `onTimeout(startId, fgsType)` (API 34 `dataSync` calls
 *   `onTimeout(startId)`); the service cancels the job (which then
 *   ends as `time_limit`) and always stops promptly, or the system
 *   crashes the app (`ForegroundServiceDidNotStopInTimeException`).
 *
 * Ongoing notification in Spanish/English with progress and a Cancel
 * action; a partial wake lock is held for the whole job, never
 * overwritten while held, and released in `releaseForeground`/`onDestroy`.
 */
class TranscriptionService : Service() {

  private var wakeLock: PowerManager.WakeLock? = null
  @Volatile private var worker: Thread? = null
  @Volatile private var notifyLang: String? = null

  /** Pure ownership gate (REG-001). Guarded internally. */
  private val ownership = ServiceOwnership()

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    ownership.noteStart(startId)
    when (intent?.action) {
      ACTION_CANCEL -> {
        // D4: CANCEL becomes the latest start id so the terminal
        // stop covers it; never stop here while owned (that would
        // kill the running job). While idle (owning nothing) tear
        // down, or a fresh instance started via startForegroundService
        // without startForeground crashes the app.
        try {
          TranscriptionController.requestCancel()
        } catch (_: Throwable) {
        }
        if (!ownership.hasOwner()) {
          try {
            stopSelf(startId)
          } catch (_: Throwable) {
          }
        }
        return START_NOT_STICKY
      }
      else -> {
        val itemId = intent?.getStringExtra(EXTRA_ITEM_ID)
        val audioPath = intent?.getStringExtra(EXTRA_AUDIO_PATH)
        val diarize = intent?.getBooleanExtra(EXTRA_DIARIZE, false) == true
        // Defect 1: never touch notifyLang before the refusal checks.
        val lang = intent?.getStringExtra(EXTRA_LANG)?.takeIf { it == "es" || it == "en" }
        if (itemId.isNullOrEmpty() || audioPath.isNullOrEmpty()) {
          // D5: invalid extras never belong to a reservation: stop
          // only when nothing runs, never a running job. A fresh idle
          // instance still needs the teardown (else
          // ForegroundServiceDidNotStartInTimeException).
          val busy = try {
            TranscriptionController.isBusy()
          } catch (_: Throwable) {
            false
          }
          if (busy || ownership.hasOwner()) return START_NOT_STICKY
          try {
            stopSelf(startId)
          } catch (_: Throwable) {
          }
          return START_NOT_STICKY
        }
        // D3/REG-001: synchronous ownership claim (main thread).
        val busy = try {
          TranscriptionController.isBusy()
        } catch (_: Throwable) {
          false
        }
        val claimed = try {
          ownership.claim(startId, busy)
        } catch (_: Throwable) {
          false
        }
        if (!claimed) {
          // Refused: no lang change, free the plugin reservation so a
          // later start can reserve; stop only while owning nothing
          // (fresh instance teardown), never a running job.
          try {
            TranscriptionController.releaseReservation()
          } catch (_: Throwable) {
          }
          if (!ownership.hasOwner()) {
            try {
              stopSelf(startId)
            } catch (_: Throwable) {
            }
          }
          return START_NOT_STICKY
        }
        notifyLang = lang
        startJob(startId, itemId, audioPath, diarize)
        return START_STICKY
      }
    }
  }

  /**
   * D1: 6 h/day `mediaProcessing` cap (API 35+). Cancels the owned job
   * (it ends as `time_limit`) and always stops promptly.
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
      try {
        TranscriptionController.requestTimeout()
      } catch (_: Throwable) {
      }
      // Advisory 4: after onTimeout the service must stop, even when
      // ids mismatch or nothing is owned.
      val stopId = try {
        ownership.timeoutStopId(timeoutStartId)
      } catch (_: Throwable) {
        timeoutStartId
      }
      try {
        stopSelf(stopId)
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
      // Failed before any wake/foreground state: free the reservation,
      // clear the claim via release, and stop by the latest id.
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      val stopId = try {
        ownership.release(startId, busy = false)
      } catch (_: Throwable) {
        startId
      }
      if (stopId != null) {
        try {
          stopSelf(stopId)
        } catch (_: Throwable) {
        }
      }
      return
    } catch (_: Throwable) {
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      val stopId = try {
        ownership.release(startId, busy = false)
      } catch (_: Throwable) {
        startId
      }
      if (stopId != null) {
        try {
          stopSelf(stopId)
        } catch (_: Throwable) {
        }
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
      // Defect 2: release (which clears the owner) before anything
      // else — never clearOwner-then-release, which early-returns and
      // leaks the wake lock, foreground, and stop.
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      releaseForeground(startId)
      return
    } catch (_: Throwable) {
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
          try {
            ownership.launched()
          } catch (_: Throwable) {
          }
          return@Thread
        } catch (_: Throwable) {
          Logger.error("transcription start failed")
          try {
            ownership.launched()
          } catch (_: Throwable) {
          }
          return@Thread
        }
        // Launch window over: controller state (busy or refused) is
        // now authoritative; later starts are gated on isBusy().
        try {
          ownership.launched()
        } catch (_: Throwable) {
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

  /**
   * D4/REG-001 terminal stop. Only the owning job releases the lock
   * and foreground, and only once idle; the stop uses the latest start
   * id (`stopSelf(latest)`) so a `CANCEL` — or any newer queued start —
   * that became latest cannot strand an idle service, and a newer
   * queued start is never killed (a stale id is a no-op). Takeover
   * wins: when a new start claimed ownership first, this returns
   * without touching anything. Never plain `stopSelf()`.
   */
  private fun releaseForeground(myStartId: Int) {
    val busy = try {
      TranscriptionController.isBusy()
    } catch (_: Throwable) {
      false
    }
    val stopId: Int? = try {
      ownership.release(myStartId, busy)
    } catch (_: Throwable) {
      null
    }
    if (stopId == null) return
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
    try {
      stopSelf(stopId)
    } catch (_: Throwable) {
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
