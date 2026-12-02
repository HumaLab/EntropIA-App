package app.tauri.capture

/**
 * T31 S6/S7 session-bound audio-focus ownership (JVM-testable, no Android imports).
 *
 * S22 0.1.19 device log: recording 1 requested transient focus
 * (`USAGE_VOICE_COMMUNICATION`, client `...@70c5433`) and its entry stayed
 * in the focus stack. When recording 2 requested focus, the system
 * propagated the transient loss to the STALE listener
 * (`dispatching onAudioFocusChange(-2) to ...@70c5433`), which set the
 * shared `focusLost` latch and the tick auto-paused the new recording
 * ~1 s after it started (`MediaRecorderJNI pause` at 04:33:02.630).
 *
 * The contract this file pins:
 *
 * - One focus request per recording session: starting a session abandons
 *   any outstanding request first, always with the SAME handle object the
 *   backend returned (the platform unregisters exactly that request).
 * - Every exit path (stop, failure, service destroy, a new start while
 *   something is outstanding) funnels into [endSession].
 * - The focus listener is bound to its session: callbacks carry the token
 *   captured at request time and are ignored once the session ended, so a
 *   stale listener can never pause a newer recording.
 * - Focus GAIN on the live session is forwarded too, so the controller can
 *   clear the transient-loss latch; a permanent LOSS is forwarded but is
 *   not an interruption ([InterruptionDetector.focusChangeInterrupts]).
 *
 * Production wires one `AudioManager` (from the application context) per
 * session into [FocusBackend]; tests inject a fake.
 */
internal interface FocusBackend {
  /**
   * Requests transient recording focus, routing every focus change to
   * [onChange]. Returns an opaque handle for [abandonFocus], or null when
   * focus is unavailable (fail-open: the tick's mode/silenced polling
   * still detects real calls).
   */
  fun requestFocus(onChange: (Int) -> Unit): Any?

  /** Abandons a handle previously returned by [requestFocus]. */
  fun abandonFocus(handle: Any?)
}

/** Fail-open backend: records nothing, abandons nothing. */
internal object NoopFocusBackend : FocusBackend {
  override fun requestFocus(onChange: (Int) -> Unit): Any? = null
  override fun abandonFocus(handle: Any?) {}
}

/**
 * Owns the session token and the outstanding focus handle. All methods are
 * monitor-safe; callbacks fire outside the monitor and never throw into
 * the platform listener.
 */
internal class RecordingFocusManager {
  var backend: FocusBackend = NoopFocusBackend

  /**
   * Live-session focus changes (both loss and gain). The controller sets
   * its transient-loss latch from these and keeps interruption marking on
   * the existing [InterruptionDetector] rules.
   */
  var onSessionFocusChange: ((session: Long, change: Int) -> Unit)? = null

  private var generation = 0L
  private var liveSession = -1L
  private var liveHandle: Any? = null

  /** Token of the session currently owning focus, -1 when none does. */
  @get:Synchronized
  val currentSession: Long
    get() = liveSession

  /**
   * Starts a session: abandons any outstanding request first (same handle),
   * then requests focus for the new token. Returns the session token.
   */
  @Synchronized
  fun startSession(): Long {
    abandonLocked()
    generation += 1
    val token = generation
    val handle = try {
      backend.requestFocus { change -> onFocusChange(token, change) }
    } catch (_: Exception) {
      null
    }
    liveHandle = handle
    liveSession = token
    return token
  }

  /** Ends the session, abandoning the outstanding request, if any. */
  @Synchronized
  fun endSession() {
    abandonLocked()
    liveSession = -1L
  }

  private fun onFocusChange(token: Long, change: Int) {
    val fire = synchronized(this) {
      if (token != liveSession) return
      onSessionFocusChange
    }
    try {
      fire?.invoke(token, change)
    } catch (_: Exception) {
    }
  }

  private fun abandonLocked() {
    val handle = liveHandle
    liveHandle = null
    if (handle == null) return
    try {
      backend.abandonFocus(handle)
    } catch (_: Exception) {
    }
  }
}
