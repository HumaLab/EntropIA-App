package app.tauri.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.tauri.Logger
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
  /**
   * T6 S5b sticky pause reason (`interruption`) kept while a call holds
   * the recorder paused. Cleared on resume, stop and start.
   */
  val pauseReason: String? = null,
  /** Audio-timeline ms (pauses excluded) frozen at the auto-pause. */
  val interruptionAtMs: Long? = null,
  /**
   * True while the call still holds the mic, false once it ended and the
   * paused recorder waits for the user to tap Resume. Null when the pause
   * was not an interruption.
   */
  val interruptionActive: Boolean? = null,
  /**
   * T6 S5b M1 session interruption marks (segment-relative audio ms).
   * Durable in the sidecar; the UI adds any missing store markers from
   * this list on mount, restart and after the stop.
   */
  val interruptionMarks: List<Long> = emptyList(),
  /** T7 S5c currently used input ({type,name}); builtin when default. */
  val inputDeviceType: String? = null,
  val inputDeviceName: String? = null,
  /** T7 S5c true when the pick failed and the built-in mic is used. */
  val inputFallback: Boolean = false,
  /** T7 S5c true after the external mic disconnects mid-recording. */
  val inputChanged: Boolean = false,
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
 * delegate to it. Fast state transitions run under the monitor; every slow
 * storage/file call (StatFs reads, ADTS truncation, session writes on the
 * tick path) runs on the single recordingIo worker, with notification
 * updates posted back to the main looper. The service runs on the main
 * thread while plugin commands arrive on background threads.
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
  /** T6 S5b last auto-pause reason, sticky in status until resume/stop/start. */
  @Volatile var pauseReason: String? = null
  /** Audio-timeline ms frozen at the auto-pause (the UI marks it once). */
  @Volatile var interruptionAtMs: Long? = null
  /** False once the call ends while the recorder stays paused. */
  @Volatile var interruptionActive: Boolean? = null
  /** T6 S5b L1 app language for the notification (`es`/`en`, else device locale). */
  @Volatile var appLang: String? = null
  /**
   * T6 S5b live focus signal, fail-open: only a transient loss sets it
   * (B1: a permanent loss is not an interruption and never latches).
   * Cleared on resume, which also re-arms the focus watch.
   */
  @Volatile private var focusLost = false
  /** T7 S5c currently used input bucket (`builtin` when default). */
  @Volatile var inputType: String = InputDevices.TYPE_BUILTIN
  @Volatile var inputName: String? = null
  /** T7 S5c true when the pick failed and we record on the built-in mic. */
  @Volatile var inputFallback: Boolean = false
  /** T7 S5c sticky: the external mic disconnected mid-recording. */
  @Volatile var inputChanged: Boolean = false
  /**
   * T7 S5c true while OUR Bluetooth SCO / communication-device route is
   * active. The tick excludes our own MODE_IN_COMMUNICATION from the
   * call detection while this holds (pinned by InputDevicesTest).
   */
  @Volatile var ownScoActive: Boolean = false
  private var activeInputId: Int? = null
  private var scoStarted: Boolean = false
  private var communicationDeviceSet: Boolean = false
  /**
   * B2 previous `AudioManager.mode` before our SCO route parked it in
   * MODE_IN_COMMUNICATION; restored on clear when the mode is still ours.
   */
  private var previousAudioMode: Int? = null
  /**
   * B2 a Bluetooth SCO wait is in flight (route requested, recorder not
   * yet set up). A second start while true is a no-op, like an active
   * recording; stop() cancels the wait via [startGen].
   */
  @Volatile private var btStarting: Boolean = false
  /** Generation bumped on every reset: a stale BT wait stands down. */
  @Volatile private var startGen: Long = 0L
  /**
   * L20 R3-002: single start reservation shared with the plugin. The plugin
   * takes it in one synchronized step instead of the two loose reads, and
   * the service releases it after `start()` fixed the state.
   */
  val startReservation = StartReservation()
  private var deviceCallback: AudioDeviceCallback? = null
  /** T6 S5b B2 grace window end (uptime ms) after a user resume. */
  private var resumeGraceUntilMs = 0L
  /** T6 S5b M1 marks of this session (segment-relative audio ms). */
  private var sessionInterruptionMarks = mutableListOf<Long>()
  /** T31 S6/S7 logcat tag for device-verifiable session lines (INFO: release-visible). */
  internal const val RECORD_TAG = "EntropiaRecording"
  /**
   * T31 S6/S7 session-bound focus ownership: one request per session, the
   * SAME handle abandoned on every exit, stale callbacks ignored by token.
   */
  private val focusManager = RecordingFocusManager()
  /** Live focus session token (-1 when no session owns focus). */
  @Volatile private var focusSession: Long = -1L

  /**
   * T31 S6/S7 device line (start/pause/resume/stop/focus-change) with the
   * session token, so a device test can verify the focus lifecycle from
   * logcat. Plain `Log.i`: [Logger] only logs debug builds.
   */
  private fun recordingLog(session: Long, event: String, detail: String = "") {
    try {
      val extra = if (detail.isEmpty()) "" else " $detail"
      android.util.Log.i(RECORD_TAG, "sess=$session $event$extra")
    } catch (_: Exception) {
    }
  }

  private var recorder: MediaRecorder? = null
  private var wakeLock: PowerManager.WakeLock? = null
  @Volatile private var appContext: Context? = null
  private var startRealtimeMs: Long = 0L
  private var pausedAccumMs: Long = 0L
  private var pauseStartMs: Long = 0L
  private var pendingResume: PendingResume? = null
  private var sessionStartedAt: Long = 0L
  private var lastCheckpointMs: Long = 0L

  /** T6 S5b B2 grace after a user resume: focus/silenced don't re-pause. */
  private const val RESUME_GRACE_MS = 4_000L

  /**
   * T15 S6 single background worker for the tick's storage/file IO
   * (StatFs reads, low-space finalize, truncations, sidecar writes).
   * The cadence stays on the main looper; every slow call runs here and
   * notification updates post back to [tickHandler]. Single-threaded so
   * checkpoints, truncations and session writes stay ordered.
   */
  private val recordingIo = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "RecordingIO").apply { isDaemon = true }
  }
  private val tickScheduler =
    RecordingTickScheduler(recordingIo) { SystemClock.elapsedRealtime() }

  private val tickHandler = Handler(Looper.getMainLooper())
  private val tick = object : Runnable {
    override fun run() {
      val ctx = appContext ?: return
      // Fast volatile reads only: the main thread never blocks here and
      // never touches storage; the worker re-checks under the monitor.
      if (state != STATE_RECORDING && state != STATE_PAUSED) return
      if (tickScheduler.isStopping()) return
      tickScheduler.requestTick(Runnable { doTickIo(ctx) })
      // Cadence stays on the main looper; an in-flight worker tick drops
      // the overlap instead of queueing behind a large truncation.
      tickHandler.postDelayed(this, RecordingTick.INTERVAL_MS)
    }
  }

  /**
   * T15 S6 worker side of the tick (never the main thread): one StatFs
   * read shared by the guard and the text, then either the ordered
   * low-space stop or the interruption guard plus the notification and
   * sidecar refresh. UI updates post back to the main looper.
   */
  private fun doTickIo(ctx: Context) {
    val free = try {
      StorageStat.freeBytes(ctx.filesDir)
    } catch (_: Exception) {
      Long.MAX_VALUE
    }
    val decision = synchronized(this) {
      RecordingTick.decide(state, free, tickScheduler.isStopping())
    }
    if (decision == RecordingTick.Decision.STOP_LOW_SPACE) {
      checkStorageAndStopIfLow(ctx, free)
      return
    }
    if (decision != RecordingTick.Decision.REFRESH) return
    synchronized(this) {
      if (tickScheduler.isStopping()) return
      if (state != STATE_RECORDING && state != STATE_PAUSED) return
      checkInterruption(ctx)
      if (state != STATE_RECORDING && state != STATE_PAUSED) return
      val notification = try {
        buildNotification(ctx, free)
      } catch (_: Exception) {
        return
      }
      postNotify(ctx, notification, NOTIFICATION_ID)
      checkpointSession()
    }
  }

  /** Posts a notification update back to the main looper. */
  private fun postNotify(context: Context, notification: Notification, id: Int = NOTIFICATION_ID) {
    try {
      tickHandler.post {
        try {
          notify(context, notification, id)
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
      try {
        notify(context, notification, id)
      } catch (_: Exception) {
      }
    }
  }

  /** Posts the sticky low-space note back to the main looper. */
  private fun postNotifyLowSpace(context: Context) {
    try {
      tickHandler.post {
        try {
          notifyLowSpaceStopped(context)
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
    }
  }

  /** Live call mode, fail-open: unknown counts as calm. */
  private fun readAudioMode(context: Context): Int {
    return try {
      val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      audio?.mode ?: InterruptionDetector.MODE_NORMAL
    } catch (_: Exception) {
      InterruptionDetector.MODE_NORMAL
    }
  }

  /**
   * T6 S5b B3 silenced check, API 29+, fail-open: reads OUR OWN
   * `MediaRecorder.activeRecordingConfiguration` while recording, never
   * another app's config from a callback list. Only called while
   * recording; once paused the config vanishes, so the ended banner
   * follows the mode/focus signals instead.
   */
  private fun readOwnSilenced(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
    return try {
      recorder?.activeRecordingConfiguration?.isClientSilenced == true
    } catch (_: Exception) {
      false
    }
  }

  /**
   * T6 S5b tick guard: while recording with a call on the mic, pause
   * through the user-pause path and mark the reason sticky; while paused
   * for an interruption, track whether the call is still active so the
   * notification and the UI banner flip to «Tap Resume» when it ends.
   * Never resumes on its own.
   *
   * B2: inside the grace window after a user resume, stale focus/silenced
   * signals don't re-pause; a live call mode still does.
   */
  @Synchronized
  fun checkInterruption(context: Context) {
    val mode = readAudioMode(context)
    val sco = ownScoActive
    if (state == STATE_RECORDING) {
      var silenced = readOwnSilenced()
      var lost = focusLost
      if (InterruptionDetector.isInResumeGrace(SystemClock.elapsedRealtime(), resumeGraceUntilMs)) {
        silenced = false
        lost = false
      }
      if (InterruptionDetector.shouldAutoPause(state, mode, silenced, lost, sco)) {
        pause(InterruptionDetector.PAUSE_REASON_INTERRUPTION)
      }
      return
    }
    if (state == STATE_PAUSED && pauseReason == InterruptionDetector.PAUSE_REASON_INTERRUPTION) {
      val over = InterruptionDetector.isInterruptionOver(pauseReason, mode, false, focusLost, sco)
      interruptionActive = !over
    }
  }

  /**
   * T6 S5b focus watch, fail-open.
   *
   * The recorder holds AUDIOFOCUS_GAIN_TRANSIENT with
   * USAGE_VOICE_COMMUNICATION + CONTENT_TYPE_SPEECH: an interview records
   * speech like a call, so a real call takes the focus and a transient
   * loss auto-pauses. USAGE_ASSISTANT is for assistant sessions, not user
   * recordings. TRANSIENT (not GAIN) so background music resumes when the
   * recording stops. B1: a permanent LOSS (another app started media) is
   * NOT an interruption and never latches; GAIN clears a transient loss;
   * LOSS_TRANSIENT_CAN_DUCK is ignored (no audio output to duck). Mode
   * polling plus the own-config silenced check still detect calls when
   * focus is denied.
   *
   * On API 24-25 the same transient hint travels as STREAM_VOICE_CALL.
   */
  private fun requestRecordingFocus(context: Context) {
    try {
      // T31 S6/S7: a single AudioManager (the app's) serves both the
      // request and the matching abandon, and the SAME request object (or
      // listener pre-O) travels to the abandon. Recording 1 requested
      // through one wrapper and abandoned through another, so its stack
      // entry survived; recording 2 then took a TRANSIENT loss dispatched
      // to the stale listener and auto-paused 1 s after starting (S22).
      val app = try {
        context.applicationContext ?: context
      } catch (_: Exception) {
        context
      }
      val audio = try {
        app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      } catch (_: Exception) {
        null
      }
      focusManager.backend = if (audio != null) AndroidFocusBackend(audio) else NoopFocusBackend
      focusManager.onSessionFocusChange = { session, change ->
        try {
          // T31 S6/S7 device line: every focus change lands here with its
          // session, so a stale dispatch is visible in logcat.
          recordingLog(session, "focus-change", "change=$change")
          if (InterruptionDetector.focusChangeInterrupts(change)) {
            focusLost = true
          } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
            focusLost = false
          }
        } catch (_: Exception) {
        }
      }
      focusSession = focusManager.startSession()
      recordingLog(focusSession, "focus-request")
    } catch (e: Exception) {
      Logger.error("Audio focus request failed: ${e.message}")
    }
  }

  /**
   * T31 S6/S7: abandons the live request with the SAME object (and the
   * same AudioManager) that requested it, then drops the session token so
   * any late callback from the dead listener is ignored. Every exit path
   * (stop, failure, service destroy, superseded start) funnels here.
   */
  private fun releaseFocus(context: Context) {
    try {
      focusManager.endSession()
    } catch (_: Exception) {
    }
    focusSession = -1L
    focusLost = false
  }

  /**
   * T31 S6/S7 per-session backend: the SAME AudioManager instance serves
   * the request and the abandon, and the SAME handle object travels both
   * ways, so the platform unregisters exactly the live entry.
   */
  private class AndroidFocusBackend(private val audio: AudioManager) : FocusBackend {
    override fun requestFocus(onChange: (Int) -> Unit): Any? {
      val listener = AudioManager.OnAudioFocusChangeListener { change ->
        try {
          onChange(change)
        } catch (_: Exception) {
        }
      }
      return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val attributes = AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
          .setAudioAttributes(attributes)
          .setOnAudioFocusChangeListener(listener)
          .build()
        try {
          audio.requestAudioFocus(request)
        } catch (_: Exception) {
          return null
        }
        request
      } else {
        @Suppress("DEPRECATION")
        try {
          audio.requestAudioFocus(
            listener,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
          )
        } catch (_: Exception) {
          return null
        }
        listener
      }
    }

    override fun abandonFocus(handle: Any?) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val request = handle as? AudioFocusRequest ?: return
        try {
          audio.abandonAudioFocusRequest(request)
        } catch (_: Exception) {
        }
      } else {
        val listener = handle as? AudioManager.OnAudioFocusChangeListener ?: return
        try {
          @Suppress("DEPRECATION")
          audio.abandonAudioFocus(listener)
        } catch (_: Exception) {
        }
      }
    }
  }

  /**
   * S5a tick guard: when free space drops below [StorageGuard.STOP_MARGIN_BYTES],
   * stop cleanly through the user-stop path (valid ADTS file, finished session
   * with a `low_space` marker) and keep the reason sticky for status polls.
   * Returns true when a stop was claimed.
   *
   * T15 S6: claims the ordered async stop and returns; the single worker
   * finalizes (truncation included) off the caller's thread, so this never
   * runs storage IO inline anymore.
   */
  fun checkStorageAndStopIfLow(
    context: Context,
    freeBytes: Long = StorageStat.freeBytes(context.filesDir)
  ): Boolean {
    synchronized(this) {
      if (!RecordingTickStopMachine.canClaimStop(state, tickScheduler.isStopping())) return false
      if (!StorageGuard.shouldStop(freeBytes)) return false
    }
    if (!requestStopAsync(context, null, StorageGuard.STOP_REASON_LOW_SPACE)) return false
    postNotifyLowSpace(context)
    return true
  }

  /** Refreshes the session sidecar about every 10 s while recording. */
  @Synchronized
  private fun checkpointSession() {
    val current = path ?: return
    if (state != STATE_RECORDING && state != STATE_PAUSED) return
    val now = SystemClock.elapsedRealtime()
    if (!RecordingTick.shouldCheckpoint(now, lastCheckpointMs)) return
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
        elapsedMs = elapsedMs(),
        interruptions = sessionInterruptionMarks.toList()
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
    resumeJoinMs: Long = 0L,
    inputDeviceId: String? = null
  ): String? {
    // T15 S6: a claimed stop owns the finalize; starting now would race
    // the truncation of the previous file, so refuse fast instead of
    // interleaving. T15 S5c: single source in RecordingStartGuard, also
    // used by the plugin guard before reserving (last-line defense here).
    if (tickScheduler.isStopping()) {
      return RecordingStartGuard.STOPPING_ES
    }
    if (state == STATE_RECORDING || state == STATE_PAUSED || btStarting) {
      // T13 S5c: a resume ignored during the BT wait must never look like
      // success (null). Report the mic-connecting message so the service
      // path cleans the orphan segment instead of leaving resumeSegment
      // set with no audio ever appended.
      if (btStarting && resumeOriginal != null) return ScoWait.RESUME_BT_CONNECTING_ES
      return null
    }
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
    // T7 S5c input routing: resolve the pick against the live list.
    // Null/blank/builtin keeps the default path (no setPreferredDevice).
    // A gone pick or a failed BT route falls back to the built-in mic and
    // reports inputFallback so the UI explains it. SCO parks the mode in
    // MODE_IN_COMMUNICATION, excluded from the call detection while our
    // own BT session is active. MediaRecorder stays at 48 kHz AAC: the
    // 8/16 kHz SCO stream resamples in the framework.
    val resolved = resolveRecordingInput(context, inputDeviceId)
    inputType = resolved.usedType
    inputName = resolved.usedName
    inputFallback = resolved.fallback
    inputChanged = false
    activeInputId = resolved.activeId
    // B2: a requested BT route must confirm before prepare(). The request
    // above is instant; the confirmation waits up to 3 s (API 31+) / 5 s
    // (pre-31) and never blocks the main thread: on-main the remainder of
    // the start continues on a background thread (the UI polls status,
    // still idle, with its own starting latch); off-main it waits inline.
    // A timeout clears the route and falls back to the built-in mic.
    if (resolved.needsBtWait && !resolved.fallback) {
      if (isMainThread()) {
        btStarting = true
        try {
          notify(context, buildNotification(context))
        } catch (_: Exception) {
        }
        val gen = startGen
        val pendingPreferred = resolved.preferredId
        val pendingBuiltin = resolved.builtinName
        Thread {
          val ready = awaitBtRouteReady(context, resolved)
          synchronized(this@RecordingController) {
            // R1: a stale wait (superseded generation) stands down WITHOUT
            // touching btStarting or the route — stop() already cleared
            // them, and the newer start owns both now.
            if (ScoWait.shouldStandDown(gen, startGen) || !btStarting) {
              return@synchronized
            }
            btStarting = false
            var preferred = pendingPreferred
            if (!ready) {
              try {
                clearBluetoothRoute(context)
              } catch (_: Exception) {
              }
              inputFallback = true
              inputType = InputDevices.TYPE_BUILTIN
              inputName = pendingBuiltin
              activeInputId = null
              preferred = null
            }
            val err = finishStart(
              service, context, outputPath, resumeOriginal, resumeJoinMs,
              preferred, pendingBuiltin
            )
            if (err != null) {
              try {
                service.stopSelf()
              } catch (_: Exception) {
              }
            }
          }
        }.apply { isDaemon = true; start() }
        return null
      }
      val ready = awaitBtRouteReady(context, resolved)
      if (!ready) {
        try {
          clearBluetoothRoute(context)
        } catch (_: Exception) {
        }
        inputFallback = true
        inputType = InputDevices.TYPE_BUILTIN
        inputName = resolved.builtinName
        activeInputId = null
        return finishStart(
          service, context, outputPath, resumeOriginal, resumeJoinMs,
          null, resolved.builtinName
        )
      }
    }
    return finishStart(
      service, context, outputPath, resumeOriginal, resumeJoinMs,
      resolved.preferredId, resolved.builtinName
    )
  }

  /**
   * Remainder of [start] after input routing (and the B2 BT wait): recorder
   * setup, wake lock, focus watch and session write. Callers hold the
   * monitor. Returns null on success, or a Spanish error (the state is
   * already ERROR, like the inline path it was extracted from).
   */
  private fun finishStart(
    service: Service,
    context: Context,
    outputPath: String,
    resumeOriginal: String?,
    resumeJoinMs: Long,
    preferredId: String?,
    builtinName: String?
  ): String? {
    val parent = File(outputPath).parentFile
    // T31 S6: a half-built recorder from a failed start is released in the
    // catch below: without this it leaked, and the GC finalizer tore it
    // down at an arbitrary later time (S22 showed `finalize/release` with
    // no prior stop while recording 1 continued).
    var failedRecorder: MediaRecorder? = null
    try {
      parent?.mkdirs()
      val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(context)
      } else {
        @Suppress("DEPRECATION")
        MediaRecorder()
      }
      failedRecorder = mr
      mr.setAudioSource(MediaRecorder.AudioSource.MIC)
      mr.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
      mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
      mr.setAudioSamplingRate(48_000)
      mr.setAudioChannels(1)
      mr.setAudioEncodingBitRate(128_000)
      // T7 S5c external mic: route before prepare() (API 28+). A throw
      // falls back to the built-in mic instead of failing the start.
      if (preferredId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        try {
          val audioForPref = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
          val info = audioForPref?.let { findAudioDevice(it, preferredId) }
          if (info != null) {
            mr.setPreferredDevice(info)
          } else {
            // Minor 1: a BT pick that vanished after its route started
            // must release the route when falling back.
            if (ownScoActive) {
              try {
                clearBluetoothRoute(context)
              } catch (_: Exception) {
              }
            }
            inputFallback = true
            inputType = InputDevices.TYPE_BUILTIN
            inputName = builtinName
            activeInputId = null
          }
        } catch (e: Exception) {
          Logger.error("setPreferredDevice failed: ${e.message}")
          // Minor 1: same route release on a BT pick.
          if (ownScoActive) {
            try {
              clearBluetoothRoute(context)
            } catch (_: Exception) {
            }
          }
          inputFallback = true
          inputType = InputDevices.TYPE_BUILTIN
          inputName = builtinName
          activeInputId = null
        }
      }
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
      failedRecorder = null
    } catch (e: Exception) {
      Logger.error("Recording start failed: ${e.message}")
      try {
        failedRecorder?.release()
      } catch (_: Exception) {
      }
      failedRecorder = null
      clearBluetoothRoute(context)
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
    // T6 S5b: arm the transient focus watch (fail-open); the tick polls
    // the call mode and our own silenced config on every device.
    requestRecordingFocus(context)
    registerDeviceCallback(context)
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
    recordingLog(focusSession, "start", "file=${java.io.File(outputPath).name}")
    appContext?.let { notify(it, buildNotification(it)) }
    tickHandler.removeCallbacks(tick)
    tickHandler.postDelayed(tick, 1000)
    return null
  }

  /**
   * Pauses the ongoing recording. Returns null on success (idempotent), or an
   * error message in Spanish.
   *
   * T6 S5b [reason] marks an automatic pause (`interruption`): the audio
   * timeline freezes at the auto-pause and the status keeps it sticky so
   * the UI adds exactly one «interrupción» marker. A user pause carries
   * no reason and adds no marker.
   */
  @Synchronized
  fun pause(reason: String? = null): String? {
    // T15 S6: while a stop owns the finalize the clock is already frozen;
    // a new pause would race it, so refuse (an already-paused call stays
    // idempotent).
    if (tickScheduler.isStopping()) {
      if (state == STATE_PAUSED) return null
      return "No hay grabación activa"
    }
    if (state == STATE_PAUSED) return null
    if (state != STATE_RECORDING) return "No hay grabación activa"
    return try {
      recorder?.pause()
      pauseStartMs = SystemClock.elapsedRealtime()
      state = STATE_PAUSED
      if (reason != null) {
        pauseReason = reason
        // The clock froze above: this is the audio timeline at the pause.
        interruptionAtMs = elapsedMs()
        interruptionActive = true
        if (reason == InterruptionDetector.PAUSE_REASON_INTERRUPTION) {
          // T6 S5b M1 durable mark (segment-relative; the UI adds the
          // join offset, the stop path shifts to the joined timeline).
          interruptionAtMs?.let { sessionInterruptionMarks.add(it) }
        }
      }
      updateSessionState(SessionStore.STATE_PAUSED)
      appContext?.let { ctx -> postNotify(ctx, buildNotification(ctx)) }
      recordingLog(focusSession, "pause", "reason=${reason ?: "user"}")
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
    // T15 S6: a claimed stop owns the finalize; resuming now would race
    // it, so refuse instead of interleaving (a recording call stays
    // idempotent).
    if (tickScheduler.isStopping()) {
      if (state == STATE_RECORDING) return null
      return "No hay grabación en pausa"
    }
    if (state == STATE_RECORDING) return null
    if (state != STATE_PAUSED) return "No hay grabación en pausa"
    val ctx = appContext
    // T6 S5b B2: only a live call refuses the resume; stale focus/silenced
    // flags never do (they clear below and the focus watch re-arms).
    val modeNow = if (ctx != null) readAudioMode(ctx) else InterruptionDetector.MODE_NORMAL
    if (InterruptionDetector.shouldRefuseResume(modeNow, false, focusLost, ownScoActive)) {
      return "La llamada sigue en curso; esperá a que termine para reanudar"
    }
    // S5a: resuming with the margin gone is a refusal, the pause is kept.
    if (ctx != null && !StorageGuard.canStart(StorageStat.freeBytes(ctx.filesDir))) {
      return "No hay espacio suficiente para continuar la grabación"
    }
    return try {
      recorder?.resume()
      pausedAccumMs += SystemClock.elapsedRealtime() - pauseStartMs
      pauseStartMs = 0L
      state = STATE_RECORDING
      // T6 S5b: resuming clears the interruption (the marker is already
      // in the store, added once by the UI when the auto-pause landed).
      pauseReason = null
      interruptionAtMs = null
      interruptionActive = null
      // T6 S5b B1: drop stale signals and re-arm the focus watch so a
      // latched loss can't loop the next resume; the 4 s grace keeps a
      // stale focus/silenced signal from re-pausing at once (B2).
      focusLost = false
      if (ctx != null) {
        releaseFocus(ctx)
        requestRecordingFocus(ctx)
      }
      resumeGraceUntilMs = SystemClock.elapsedRealtime() + RESUME_GRACE_MS
      updateSessionState(SessionStore.STATE_RECORDING)
      appContext?.let { ctx -> postNotify(ctx, buildNotification(ctx)) }
      recordingLog(focusSession, "resume")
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
   *
   * T15 S6: claims the single stop gate, then finalizes in fast-monitored
   * phases with the slow ADTS truncation/append outside the monitor, so a
   * hundreds-of-MB finalize never blocks the main thread behind the lock.
   * Service/tick callers prefer [requestStopAsync] to stay off the main
   * looper; the plugin path calls this synchronously from its background
   * thread. S6: the original is never re-encoded, only cut at the last
   * complete ADTS frame (plus the pre-existing whole-frame resume join).
   */
  fun stop(context: Context, service: Service?, stopReason: String? = null): StopOutcome {
    synchronized(this) {
      // B2: cancel a BT SCO wait in flight (state is still idle, path is
      // set). The background completion stands down via the generation
      // check and records nothing.
      if (btStarting) {
        startGen++
        btStarting = false
        try {
          clearBluetoothRoute(context)
        } catch (_: Exception) {
        }
        activeInputId = null
        ownScoActive = false
        // R2: the foreground state was already claimed: tear the service
        // down like the normal stop path when no instance travels along.
        if (service == null) {
          try {
            appContext?.let { ctx ->
              ctx.stopService(Intent(ctx, RecordingService::class.java))
            }
          } catch (_: Exception) {
          }
        }
        return StopOutcome(null, "No hay grabación activa")
      }
      // T15 S6 ordered gate: a stop already in flight dedupes here without
      // replaying the previous file; anything else must be recording.
      if (!RecordingTickStopMachine.canClaimStop(state, tickScheduler.isStopping())) {
        // A repeated stop never replays the previous file.
        return StopOutcome(null, "No hay grabación activa")
      }
      if (!tickScheduler.tryClaimStop()) {
        return StopOutcome(null, "No hay grabación activa")
      }
    }
    try {
      return stopPhases(context, service, stopReason)
    } finally {
      tickScheduler.finishStop()
    }
  }

  /**
   * T15 S6 async stop for main-thread callers (tick, notification action,
   * system destroy): claims the single stop gate synchronously (fast, never
   * storage IO) and finalizes on the background worker. Returns true when
   * the stop was claimed; the sticky low-space note (if any) is posted by
   * the caller back on the main looper.
   */
  fun requestStopAsync(context: Context, service: Service?, stopReason: String? = null): Boolean {
    synchronized(this) {
      if (!RecordingTickStopMachine.canClaimStop(state, tickScheduler.isStopping())) {
        return false
      }
      if (!tickScheduler.tryClaimStop()) return false
    }
    try {
      recordingIo.execute {
        try {
          stopPhases(context, service, stopReason)
        } catch (_: Exception) {
        } finally {
          tickScheduler.finishStop()
        }
      }
    } catch (_: Exception) {
      tickScheduler.finishStop()
      return false
    }
    return true
  }

  /**
   * T15 S6 stop finalize: fast snapshot under the monitor, slow ADTS
   * truncation/append outside it, fast teardown plus session write under
   * it again. The caller holds the stop gate. S6: files keep every
   * complete frame; nothing is re-encoded.
   */
  private fun stopPhases(context: Context, service: Service?, stopReason: String?): StopOutcome {
    // Phase A (monitor, fast, no storage IO): freeze the clock, stop and
    // release the recorder, snapshot every path the finalize needs.
    val elapsed: Long
    val currentPath: String?
    val resume: PendingResume?
    val resumeJoinMs: Long
    val joinedMarks: List<Long>
    val startedAt: Long
    val stopFailed: Boolean
    synchronized(this) {
      if (state != STATE_RECORDING && state != STATE_PAUSED) {
        return StopOutcome(null, "No hay grabación activa")
      }
      // Elapsed before tearing down: stop() freezes the clock.
      elapsed = elapsedMs()
      currentPath = path
      resume = pendingResume
      var failed = false
      try {
        recorder?.stop()
      } catch (e: RuntimeException) {
        Logger.error("MediaRecorder.stop failed: ${e.message}")
        failed = true
      } catch (e: Exception) {
        Logger.error("Recording stop failed: ${e.message}")
        failed = true
      }
      releaseRecorderLocked()
      resumeJoinMs = resume?.joinMs ?: 0L
      // T6 S5b M1: marks reach the joined timeline before the reason clears
      // (a low-space stop while interrupted-paused keeps working here).
      joinedMarks = sessionInterruptionMarks.map { it + resumeJoinMs }
      startedAt = sessionStartedAt
      stopFailed = failed
    }
    // Phase B (no monitor): truncation/append may scan hundreds of MB on
    // long interviews; it touches only the snapshotted paths while the
    // gate refuses concurrent pause/resume/start/stop.
    if (currentPath == null) {
      synchronized(this) {
        finishStopTeardown(context, service, stopReason)
      }
      if (service == null) {
        try {
          context.stopService(Intent(context, RecordingService::class.java))
        } catch (e: Exception) {
          Logger.error("stopService failed: ${e.message}")
        }
      }
      return StopOutcome(null, stopErrorMessage(stopFailed, null, 0L))
    }
    if (resume != null && currentPath == resume.segmentPath) {
      val outcome = finishResumeStop(currentPath, resume, elapsed, stopFailed, stopReason, joinedMarks)
      synchronized(this) {
        finishStopTeardown(context, service, stopReason)
      }
      if (service == null) {
        try {
          context.stopService(Intent(context, RecordingService::class.java))
        } catch (e: Exception) {
          Logger.error("stopService failed: ${e.message}")
        }
      }
      return outcome
    }
    val scan = AdtsRecovery.truncateFile(File(currentPath))
    if (scan.frames == 0) {
      deleteOutputAndSession(currentPath)
      synchronized(this) {
        finishStopTeardown(context, service, stopReason)
      }
      if (service == null) {
        try {
          context.stopService(Intent(context, RecordingService::class.java))
        } catch (e: Exception) {
          Logger.error("stopService failed: ${e.message}")
        }
      }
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
    // Phase C (monitor, fast): tear the service down and publish the
    // finished session; no frame data changes here.
    synchronized(this) {
      finishStopTeardown(context, service, stopReason)
      SessionStore.write(
        RecordingSession(
          path = currentPath,
          startedAt = startedAt,
          state = SessionStore.STATE_FINISHED,
          elapsedMs = elapsed,
          durationMs = scan.durationMs,
          discardedBytes = scan.discardedBytes,
          frames = scan.frames,
          markers = stopMarkers,
          interruptions = joinedMarks
        )
      )
    }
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
    return StopOutcome(finished, stopErrorMessage(stopFailed, currentPath, scan.durationMs))
  }

  /**
   * Phase C shared teardown (callers hold the monitor): service state,
   * pending resume and sticky reasons. The finished/interrupted session
   * write itself stays with the caller so resume joins keep their marks.
   */
  private fun finishStopTeardown(context: Context, service: Service?, stopReason: String?) {
    recordingLog(focusSession, "stop", "reason=${stopReason ?: "user"}")
    stopLocked(context, service)
    pendingResume = null
    // A normal stop clears a previous sticky reason; a space stop sets it.
    lastStopReason = stopReason
    // T6 S5b: stopping clears the interruption.
    pauseReason = null
    interruptionAtMs = null
    interruptionActive = null
    sessionInterruptionMarks.clear()
  }

  /** Joins a resumed segment into its original file after stopping. */
  private fun finishResumeStop(
    segmentPath: String,
    resume: PendingResume,
    segmentElapsed: Long,
    stopFailed: Boolean,
    stopReason: String? = null,
    joinedMarks: List<Long> = emptyList()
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
        markers = markers,
        interruptions = previous?.interruptions.orEmpty() + joinedMarks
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
        elapsedMs = elapsedMs(),
        interruptions = sessionInterruptionMarks.toList()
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
      inputDeviceType = inputType,
      inputDeviceName = inputName ?: InputDevices.displayName(null, inputType),
      inputFallback = inputFallback,
      inputChanged = inputChanged,
      resumeOriginalPath = pendingResume?.originalPath,
      stopReason = lastStopReason,
      pauseReason = pauseReason,
      interruptionAtMs = interruptionAtMs,
      interruptionActive = interruptionActive,
      interruptionMarks = sessionInterruptionMarks.toList(),
      freeBytes = free,
      estimatedMinutesLeft = if (free < 0L) -1L else StorageGuard.minutesLeft(free)
    )
  }

  /**
   * Async recorder failure (error listener, or max size/duration info):
   * stop the recorder but keep the file for recovery, release the wake
   * lock, report the error in Spanish, update the notification and stop
   * the service. The next start clears the error.
   *
   * T15 S6: fast snapshot under the monitor, slow ADTS truncation outside
   * it, fast session publish under it again, so a failing hundreds-of-MB
   * file never freezes the main looper behind the lock. S6: only the
   * ADTS truncation contract, never a re-encode.
   */
  private fun failAsync(service: Service, message: String) {
    val context = appContext ?: service.applicationContext
    // Phase A (monitor, fast): freeze the failure, snapshot the file.
    val failedPath: String?
    val failedMarks: List<Long>
    val failedStartedAt: Long
    synchronized(this) {
      if (state != STATE_RECORDING && state != STATE_PAUSED) return
      // A claimed stop owns the finalize; the error listener stands down.
      if (tickScheduler.isStopping()) return
      // T31 S6/S7: capture the session before releaseFocus() drops it.
      val failedSession = focusSession
      try {
        recorder?.stop()
      } catch (_: Exception) {
      }
      releaseRecorderLocked()
      releaseFocus(context)
      try {
        clearBluetoothRoute(context)
      } catch (_: Exception) {
      }
      try {
        val am = try { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
        unregisterDeviceCallback(am)
      } catch (_: Exception) {
      }
      activeInputId = null
      ownScoActive = false
      try {
        wakeLock?.let { if (it.isHeld) it.release() }
      } catch (_: Exception) {
      }
      wakeLock = null
      state = STATE_ERROR
      error = message
      recordingLog(failedSession, "stop", "reason=failure error=$message")
      pauseReason = null
      interruptionAtMs = null
      interruptionActive = null
      // F1: capture the marks before clearing (a resumed segment shifts
      // onto the joined timeline, like stop()); the write below keeps
      // them for the «Continuar» flow.
      failedMarks = InterruptionDetector.snapshotInterruptionMarks(
        sessionInterruptionMarks,
        pendingResume?.joinMs ?: 0L
      )
      sessionInterruptionMarks.clear()
      resumeGraceUntilMs = 0L
      // The file is kept for recovery; `path` stays set for the status.
      failedPath = path
      failedStartedAt = sessionStartedAt
    }
    // Phase B (no monitor): truncation may scan hundreds of MB; the state
    // is already ERROR so concurrent stops dedupe and starts take a new
    // path while this file finalizes.
    var keptDurationMs = 0L
    var keptFrames = 0
    var keptDiscarded = 0L
    var failedEmpty = false
    if (failedPath != null) {
      val scan = try {
        AdtsRecovery.truncateFile(File(failedPath))
      } catch (_: Exception) {
        null
      }
      if (scan == null || scan.frames == 0) {
        failedEmpty = true
      } else {
        keptDurationMs = scan.durationMs
        keptFrames = scan.frames
        keptDiscarded = scan.discardedBytes
      }
    }
    // Phase C (monitor, fast): mark interrupted or clear the empty file.
    var note: Notification? = null
    synchronized(this) {
      if (failedPath != null) {
        if (failedEmpty) {
          deleteOutputAndSession(failedPath)
          path = null
        } else if (keptFrames > 0) {
          SessionStore.write(
            RecordingSession(
              path = failedPath,
              startedAt = failedStartedAt,
              state = SessionStore.STATE_INTERRUPTED,
              elapsedMs = elapsedMs(),
              durationMs = keptDurationMs,
              discardedBytes = keptDiscarded,
              frames = keptFrames,
              interruptions = failedMarks
            )
          )
        }
      }
      tickHandler.removeCallbacks(tick)
      try {
        note = buildNotification(context)
      } catch (_: Exception) {
        note = null
      }
    }
    // Notification back on the main looper; service teardown off the
    // monitor (binder calls, never storage IO).
    note?.let { postNotify(context, it, NOTIFICATION_ID) }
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
    // T6 S5b: the interruption reason clears here too.
    lastStopReason = null
    pauseReason = null
    interruptionAtMs = null
    interruptionActive = null
    sessionInterruptionMarks.clear()
    resumeGraceUntilMs = 0L
    inputFallback = false
    inputChanged = false
    if (state == STATE_ERROR) {
      state = STATE_IDLE
      error = null
      path = null
    }
  }

  private fun stopLocked(context: Context, service: Service?) {
    tickHandler.removeCallbacks(tick)
    releaseRecorderLocked()
    releaseFocus(context)
    try {
      clearBluetoothRoute(context)
    } catch (_: Exception) {
    }
    try {
      val am = try { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager } catch (_: Exception) { null }
      unregisterDeviceCallback(am)
    } catch (_: Exception) {
    }
    activeInputId = null
    ownScoActive = false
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
      // T15 S6: the async stop may finalize after the service died; a dead
      // service has no foreground to remove, so never let it break the
      // teardown that already cleared the state above.
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
          service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
          @Suppress("DEPRECATION")
          service.stopForeground(true)
        }
      } catch (_: Exception) {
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
    startGen++
    previousAudioMode = null
    lastStopReason = null
    pauseReason = null
    interruptionAtMs = null
    interruptionActive = null
    sessionInterruptionMarks.clear()
    resumeGraceUntilMs = 0L
    focusLost = false
    // T31 S6/S7: a superseding start never inherits focus: abandon any
    // outstanding request (same handle) before the new session requests.
    try {
      focusManager.endSession()
    } catch (_: Exception) {
    }
    focusSession = -1L
    inputType = InputDevices.TYPE_BUILTIN
    inputName = null
    inputFallback = false
    inputChanged = false
    ownScoActive = false
    activeInputId = null
    scoStarted = false
    communicationDeviceSet = false
    deviceCallback = null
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

  /**
   * T7 S5c resolved input for a start: which device is actually used, which
   * id (if any) goes to `setPreferredDevice`, and whether the UI must show
   * the fallback note. Pure except for the AudioManager reads; the mapping
   * itself lives in [InputDevices] (JVM-tested).
   *
   * - Null/blank/builtin: default path, no preferred device, no fallback.
   * - Gone pick: built-in with fallback.
   * - Wired/USB on API <28: built-in with fallback (no preferred-device
   *   API to honor the pick).
   * - Bluetooth: needs the SCO / communication-device route; when it fails
   *   the recorder stays on the built-in mic with fallback. SCO audio is
   *   8/16 kHz but MediaRecorder keeps 48 kHz AAC (framework resamples).
   */
  private data class ResolvedRecordingInput(
    val usedType: String,
    val usedName: String?,
    val builtinName: String?,
    val preferredId: String?,
    val fallback: Boolean,
    val activeId: Int?,
    /** B2: a BT route was requested and must confirm before prepare(). */
    val needsBtWait: Boolean = false
  )

  private fun listMappedInputs(context: Context): List<InputDevices.InputDevice> {
    return try {
      val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        ?: return emptyList()
      val infos = try {
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
      } catch (e: SecurityException) {
        // Missing BLUETOOTH_CONNECT on API 31+: the BT entries are not
        // visible. Return the rest instead of failing the list.
        return emptyList()
      } catch (_: Exception) {
        return emptyList()
      }
      InputDevices.map(
        infos.map { info ->
          InputDevices.RawInput(info.id, info.type, info.productName?.toString())
        }
      )
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun findAudioDevice(audio: AudioManager, idStr: String?): AudioDeviceInfo? {
    val id = idStr?.toIntOrNull() ?: return null
    return try {
      audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == id }
    } catch (_: Exception) {
      null
    }
  }

  private fun resolveRecordingInput(
    context: Context,
    requestedId: String?
  ): ResolvedRecordingInput {
    val mapped = listMappedInputs(context)
    val builtin = mapped.firstOrNull { it.type == InputDevices.TYPE_BUILTIN }
    val builtinName = builtin?.name
    val requested = requestedId?.takeIf { it.isNotBlank() }
    if (requested == null) {
      return ResolvedRecordingInput(
        usedType = InputDevices.TYPE_BUILTIN,
        usedName = builtinName,
        builtinName = builtinName,
        preferredId = null,
        fallback = false,
        activeId = null
      )
    }
    val target = InputDevices.findById(mapped, requested)
    if (target == null) {
      return ResolvedRecordingInput(
        usedType = InputDevices.TYPE_BUILTIN,
        usedName = builtinName,
        builtinName = builtinName,
        preferredId = null,
        fallback = true,
        activeId = null
      )
    }
    if (target.type == InputDevices.TYPE_BUILTIN) {
      return ResolvedRecordingInput(
        usedType = InputDevices.TYPE_BUILTIN,
        usedName = target.name,
        builtinName = builtinName ?: target.name,
        preferredId = null,
        fallback = false,
        activeId = null
      )
    }
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
      return ResolvedRecordingInput(
        usedType = InputDevices.TYPE_BUILTIN,
        usedName = builtinName,
        builtinName = builtinName,
        preferredId = null,
        fallback = true,
        activeId = null
      )
    }
    if (target.type == InputDevices.TYPE_BLUETOOTH) {
      val audio = try {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      } catch (_: Exception) {
        null
      }
      val device = audio?.let { findAudioDevice(it, target.id) }
      if (audio == null || device == null) {
        return ResolvedRecordingInput(
          usedType = InputDevices.TYPE_BUILTIN,
          usedName = builtinName,
          builtinName = builtinName,
          preferredId = null,
          fallback = true,
          activeId = null
        )
      }
      val routeOk = startBluetoothRoute(context, audio, device)
      if (!routeOk) {
        return ResolvedRecordingInput(
          usedType = InputDevices.TYPE_BUILTIN,
          usedName = builtinName,
          builtinName = builtinName,
          preferredId = null,
          fallback = true,
          activeId = null
        )
      }
      return ResolvedRecordingInput(
        usedType = target.type,
        usedName = target.name,
        builtinName = builtinName,
        preferredId = target.id,
        fallback = false,
        activeId = target.id.toIntOrNull(),
        needsBtWait = true
      )
    }
    return ResolvedRecordingInput(
      usedType = target.type,
      usedName = target.name,
      builtinName = builtinName,
      preferredId = target.id,
      fallback = false,
      activeId = target.id.toIntOrNull()
    )
  }

  /**
   * T7 S5c Bluetooth route for a headset mic. Android records from a BT
   * headset mic only over SCO: on API 31+ via
   * `setCommunicationDevice` (needs BLUETOOTH_CONNECT, throws
   * SecurityException without it), below 31 via `startBluetoothSco` with
   * MODE_IN_COMMUNICATION. Returns false when the route fails so the
   * caller falls back to the built-in mic.
   */
  private fun startBluetoothRoute(
    context: Context,
    audio: AudioManager,
    device: AudioDeviceInfo
  ): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
          if (!ownScoActive) {
            previousAudioMode = try {
              audio.mode
            } catch (_: Exception) {
              null
            }
          }
          val ok = audio.setCommunicationDevice(device)
          if (ok) {
            communicationDeviceSet = true
            ownScoActive = true
            // B2 minor 3: park the mode in IN_COMMUNICATION when nothing
            // owns it, so the SCO mic path actually captures on devices
            // that gate it on the mode.
            try {
              @Suppress("DEPRECATION")
              if (audio.mode == AudioManager.MODE_NORMAL) {
                @Suppress("DEPRECATION")
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
              }
            } catch (_: Exception) {
            }
            true
          } else {
            false
          }
        } catch (e: SecurityException) {
          Logger.error("BT communication device needs permission: ${e.message}")
          false
        } catch (e: Exception) {
          Logger.error("BT communication device failed: ${e.message}")
          false
        }
      } else {
        try {
          if (!ownScoActive) {
            previousAudioMode = try {
              @Suppress("DEPRECATION")
              audio.mode
            } catch (_: Exception) {
              null
            }
          }
          @Suppress("DEPRECATION")
          audio.mode = AudioManager.MODE_IN_COMMUNICATION
          audio.startBluetoothSco()
          @Suppress("DEPRECATION")
          audio.isBluetoothScoOn = true
          scoStarted = true
          ownScoActive = true
          true
        } catch (e: Exception) {
          Logger.error("Bluetooth SCO failed: ${e.message}")
          false
        }
      }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Restores the audio mode parked by [startBluetoothRoute], but only
   * when the mode is still ours (IN_COMMUNICATION with our session
   * active): a real call that took the path meanwhile is never touched.
   */
  private fun restorePreviousMode(audio: AudioManager) {
    try {
      @Suppress("DEPRECATION")
      if (ownScoActive && audio.mode == AudioManager.MODE_IN_COMMUNICATION) {
        @Suppress("DEPRECATION")
        audio.mode = previousAudioMode ?: AudioManager.MODE_NORMAL
      }
    } catch (_: Exception) {
    } finally {
      previousAudioMode = null
    }
  }

  /** Clears the BT route claimed by [startBluetoothRoute], if any. */
  private fun clearBluetoothRoute(context: Context) {
    if (!ownScoActive && !scoStarted && !communicationDeviceSet) return
    try {
      val audio = try {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      } catch (_: Exception) {
        null
      }
      if (audio != null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          if (communicationDeviceSet) {
            try {
              audio.clearCommunicationDevice()
            } catch (_: Exception) {
            }
            communicationDeviceSet = false
          }
          restorePreviousMode(audio)
        } else if (scoStarted) {
          try {
            audio.stopBluetoothSco()
          } catch (_: Exception) {
          }
          try {
            @Suppress("DEPRECATION")
            audio.isBluetoothScoOn = false
          } catch (_: Exception) {
          }
          scoStarted = false
          restorePreviousMode(audio)
        }
      }
    } catch (_: Exception) {
    } finally {
      ownScoActive = false
      scoStarted = false
      communicationDeviceSet = false
    }
  }

  /** Watches for the active external mic going away mid-recording. */
  private fun registerDeviceCallback(context: Context) {
    val target = activeInputId ?: return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    try {
      val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
      unregisterDeviceCallback(audio)
      val cb = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
          try {
            val gone = removedDevices.any { it.id == activeInputId }
            if (gone && (state == STATE_RECORDING || state == STATE_PAUSED)) {
              // MediaRecorder keeps recording on the default mic; report
              // the switch and add nothing else (no marker).
              inputChanged = true
              activeInputId = null
              try {
                appContext?.let { notify(it, buildNotification(it)) }
              } catch (_: Exception) {
              }
            }
          } catch (_: Exception) {
          }
        }
      }
      deviceCallback = cb
      try {
        audio.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
      } catch (_: Exception) {
        deviceCallback = null
      }
    } catch (_: Exception) {
    }
  }

  private fun unregisterDeviceCallback(audio: AudioManager? = null) {
    val cb = deviceCallback ?: return
    deviceCallback = null
    try {
      val manager = audio
        ?: try {
          appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        } catch (_: Exception) {
          null
        }
      manager?.unregisterAudioDeviceCallback(cb)
    } catch (_: Exception) {
    }
  }

  /**
   * R3: true while a Bluetooth SCO wait is in flight (route requested,
   * recorder not yet set up). The plugin answers a second start with the
   * pending path instead of creating a new file.
   */
  fun isStarting(): Boolean = btStarting

  /**
   * T14: `state` and the BT-wait flag read together under the controller
   * monitor, for [StartReservation.tryReserve]. The BT wait clears
   * `btStarting` and sets the final state in one monitor block, so two
   * separate reads could see `idle` and then `false` while recording.
   *
   * T15 S5c: also reads the finalizing-stop flag (`tickScheduler` is an
   * `AtomicBoolean`, so no lock-order inversion: the monitor never waits
   * on the scheduler, it only reads the atomic).
   */
  @Synchronized
  fun startSnapshot(): StartSnapshot = StartSnapshot(state, btStarting, tickScheduler.isStopping())

  /** True on the main thread: a BT wait must never block it (B2). */
  private fun isMainThread(): Boolean {
    return try {
      Looper.myLooper() == Looper.getMainLooper()
    } catch (_: Exception) {
      false
    }
  }

  /**
   * B2 confirmation that the BT route is up before `prepare()`.
   * API 31+: the communication-device id matches; below 31 the SCO link
   * is connected. Pure readiness predicates live in [ScoWait] (JVM-tested).
   */
  private fun awaitBtRouteReady(context: Context, resolved: ResolvedRecordingInput): Boolean {
    return try {
      val audio = try {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      } catch (_: Exception) {
        null
      } ?: return false
      val expectedId = resolved.preferredId?.toIntOrNull() ?: return false
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        awaitCommunicationReady(audio, expectedId, ScoWait.COMM_TIMEOUT_MS)
      } else {
        awaitScoConnected(context, ScoWait.SCO_TIMEOUT_MS)
      }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * B2 API 31+: wait up to [timeoutMs] for `getCommunicationDevice().id`
   * to match, via listener plus polling (the listener may predate us).
   * A timeout without readiness is a builtin fallback, never a failure.
   */
  private fun awaitCommunicationReady(
    audio: AudioManager,
    expectedId: Int,
    timeoutMs: Long
  ): Boolean {
    fun currentReady(): Boolean {
      return try {
        ScoWait.isCommunicationReady(audio.getCommunicationDevice()?.id, expectedId)
      } catch (_: Exception) {
        false
      }
    }
    if (currentReady()) return true
    val latch = CountDownLatch(1)
    var listener: AudioManager.OnCommunicationDeviceChangedListener? = null
    val executor = Executors.newSingleThreadExecutor()
    try {
      listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
        try {
          if (device?.id == expectedId) latch.countDown()
        } catch (_: Exception) {
        }
      }
      try {
        audio.addOnCommunicationDeviceChangedListener(executor, listener)
      } catch (_: Exception) {
        return false
      }
      val startMs = SystemClock.elapsedRealtime()
      while (!ScoWait.hasTimedOut(startMs, SystemClock.elapsedRealtime(), timeoutMs)) {
        try {
          if (latch.await(200L, TimeUnit.MILLISECONDS)) break
        } catch (_: Exception) {
          break
        }
        if (currentReady()) break
      }
      val ready = currentReady()
      val timedOut = ScoWait.hasTimedOut(startMs, SystemClock.elapsedRealtime(), timeoutMs)
      if (ScoWait.shouldFallbackOnTimeout(timedOut, ready)) return false
      return ready
    } finally {
      try {
        listener?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
      } catch (_: Exception) {
      }
      try {
        executor.shutdownNow()
      } catch (_: Exception) {
      }
    }
  }

  /**
   * B2 pre-31: wait up to [timeoutMs] for SCO_AUDIO_STATE_CONNECTED.
   * The sticky return of `registerReceiver` is the fast path when the
   * link is already up; the latch covers the async connect. Callbacks land
   * on the main thread, the wait itself runs off-main (see [start]).
   */
  private fun awaitScoConnected(context: Context, timeoutMs: Long): Boolean {
    val latch = CountDownLatch(1)
    val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(c: Context?, intent: Intent?) {
        try {
          val state = intent?.getIntExtra(
            AudioManager.EXTRA_SCO_AUDIO_STATE,
            ScoWait.SCO_STATE_DISCONNECTED
          ) ?: ScoWait.SCO_STATE_DISCONNECTED
          if (ScoWait.isScoConnected(state)) latch.countDown()
        } catch (_: Exception) {
        }
      }
    }
    var registered = false
    try {
      try {
        val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
          @Suppress("DEPRECATION")
          context.registerReceiver(receiver, filter)
        }
        registered = true
        val stickyState = sticky?.getIntExtra(
          AudioManager.EXTRA_SCO_AUDIO_STATE,
          ScoWait.SCO_STATE_DISCONNECTED
        ) ?: ScoWait.SCO_STATE_DISCONNECTED
        if (ScoWait.isScoConnected(stickyState)) return true
      } catch (_: Exception) {
        return false
      }
      val startMs = SystemClock.elapsedRealtime()
      while (!ScoWait.hasTimedOut(startMs, SystemClock.elapsedRealtime(), timeoutMs)) {
        try {
          if (latch.await(250L, TimeUnit.MILLISECONDS)) break
        } catch (_: Exception) {
          break
        }
      }
      val ready = latch.count == 0L
      val timedOut = ScoWait.hasTimedOut(startMs, SystemClock.elapsedRealtime(), timeoutMs)
      if (ScoWait.shouldFallbackOnTimeout(timedOut, ready)) return false
      return ready
    } finally {
      if (registered) {
        try {
          context.unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
      }
    }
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
    // R4: while the BT route confirms, the foreground note names it.
    val connecting = btStarting
    // T6 S5b: while a call holds the recorder, the foreground note names
    // it; once the call ends it invites the user to tap Resume (the app
    // never resumes on its own). English follows the device locale.
    val interrupted = paused && pauseReason == InterruptionDetector.PAUSE_REASON_INTERRUPTION
    val callOver = interrupted && interruptionActive == false
    val english = notificationInEnglish()
    val title = when {
      errored -> "Error de grabación"
      connecting -> if (english) "Connecting the microphone…" else "Conectando el micrófono…"
      callOver -> if (english) "Call ended. Tap Resume" else "La llamada terminó. Tocá Reanudar"
      interrupted -> if (english) {
        "Recording paused: call in progress"
      } else {
        "Grabación en pausa por una llamada"
      }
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

  /**
   * T6 S5b L1 notification language: the app language when the plugin
   * received it on start, else the device locale.
   */
  private fun notificationInEnglish(): Boolean {
    return try {
      (appLang ?: Locale.getDefault().language) == "en"
    } catch (_: Exception) {
      false
    }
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
    const val EXTRA_INPUT_DEVICE_ID = "inputDeviceId"
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    RecordingController.createChannel(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_START -> {
        // L20 R3-002: the plugin reserved this start in one synchronized
        // step; release it when the branch finishes, AFTER start() fixed
        // the state, so another caller can only reserve once state (or the
        // BT wait) already reflects this start. Orphan cleanup and
        // START_NOT_STICKY behavior unchanged.
        try {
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
            val inputDeviceId = intent.getStringExtra(EXTRA_INPUT_DEVICE_ID)
            // T13 S5c race: the plugin guard missed the BT wait (or the wait
            // started between guard and intent). A resume ignored here must
            // not be treated as continued: clean the orphan segment + sidecar
            // and keep the owning start's service alive (never stopSelf for
            // the ignored resume).
            if (resumeOriginal != null &&
              !ScoWait.canBeginResume(RecordingController.isStarting(), RecordingController.state)
            ) {
              try {
                File(outputPath).delete()
              } catch (_: Exception) {
              }
              try {
                SessionStore.read(resumeOriginal)?.let { prev ->
                  if (prev.resumeSegment == outputPath) {
                    SessionStore.write(prev.copy(resumeSegment = null))
                  }
                }
              } catch (_: Exception) {
              }
              return START_NOT_STICKY
            }
            val failure = RecordingController.start(this, outputPath, resumeOriginal, resumeJoinMs, inputDeviceId)
            if (failure != null) {
              if (failure == ScoWait.RESUME_BT_CONNECTING_ES) {
                // Same race via start() itself (btStarting flipped after the
                // pre-check): same orphan cleanup, same no-stopSelf contract.
                try {
                  File(outputPath).delete()
                } catch (_: Exception) {
                }
                try {
                  if (resumeOriginal != null) {
                    SessionStore.read(resumeOriginal)?.let { prev ->
                      if (prev.resumeSegment == outputPath) {
                        SessionStore.write(prev.copy(resumeSegment = null))
                      }
                    }
                  }
                } catch (_: Exception) {
                }
                return START_NOT_STICKY
              }
              stopSelf()
            }
          }
        } finally {
          RecordingController.startReservation.release()
        }
      }
      ACTION_STOP -> {
        // T15 S6: the truncation of a long interview (hundreds of MB) runs
        // on the worker; the main thread only claims the ordered stop here.
        RecordingController.requestStopAsync(this, this)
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
    // The system kills the service (task removed, resources): claim the
    // ordered stop and keep the file. T15 S6: the worker finalizes (and a
    // later recovery pass truncates at the last complete frame) even as the
    // service tears down, so no final flush is lost.
    try {
      RecordingController.requestStopAsync(this, this)
    } finally {
      super.onDestroy()
    }
  }
}
