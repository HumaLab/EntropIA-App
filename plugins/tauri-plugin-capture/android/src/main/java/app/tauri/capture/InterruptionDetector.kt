package app.tauri.capture

/**
 * T6 S5b pure interruption decisions (JVM-testable, no Android imports).
 *
 * A phone/VoIP call steals the microphone while recording. The signals,
 * all fail-open:
 *
 * - `AudioManager.mode`: only `MODE_IN_CALL` and `MODE_IN_COMMUNICATION`
 *   mean a call owns the audio path (M3: ringing alone never takes the
 *   mic, so `MODE_RINGTONE` never pauses). Polling `mode` needs no
 *   `READ_PHONE_STATE` permission, and the mode is the only signal
 *   authoritative enough to refuse a user resume (B1, B2).
 * - Our own session silenced: on API 29+, the tick reads our own
 *   `MediaRecorder.activeRecordingConfiguration.isClientSilenced` while
 *   recording (B3: never another app's config from a callback list).
 * - Audio-focus loss: the recorder holds `AUDIOFOCUS_GAIN_TRANSIENT`
 *   with `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH`; only a
 *   transient loss pauses. A permanent `AUDIOFOCUS_LOSS` (another app
 *   started media) is NOT an interruption (B1), and
 *   `LOSS_TRANSIENT_CAN_DUCK` is ignored: the recorder outputs no audio
 *   to duck. `USAGE_ASSISTANT` is for assistant sessions, not user
 *   recordings; TRANSIENT (not GAIN) so background music resumes on stop.
 *
 * T7 S5c: a Bluetooth headset mic records over SCO, which parks the mode
 * in `MODE_IN_COMMUNICATION` (8/16 kHz; MediaRecorder stays at 48 kHz AAC
 * and resamples). While our own BT session is active (`ownScoActive`),
 * that mode is OURS and must not auto-pause, refuse a resume or read as
 * an ongoing call; a real phone call (`MODE_IN_CALL`) still does.
 *
 * Mode and focus constants mirror `AudioManager` (`MODE_NORMAL = 0`,
 * `MODE_RINGTONE = 1`, `MODE_IN_CALL = 2`, `MODE_IN_COMMUNICATION = 3`;
 * `FOCUS_GAIN = 1`, `FOCUS_LOSS = -1`, `FOCUS_LOSS_TRANSIENT = -2`,
 * `FOCUS_LOSS_TRANSIENT_CAN_DUCK = -3`; pinned by
 * `InterruptionDetectorTest`) so this file stays import-free.
 */
object InterruptionDetector {
  /** Sticky `pauseReason` reported in status for a call-driven auto-pause. */
  const val PAUSE_REASON_INTERRUPTION = "interruption"

  const val MODE_NORMAL = 0
  /** Ringing alone never owns the mic (M3): kept only to pin the value. */
  const val MODE_RINGTONE = 1
  const val MODE_IN_CALL = 2
  const val MODE_IN_COMMUNICATION = 3

  const val FOCUS_GAIN = 1
  const val FOCUS_LOSS = -1
  const val FOCUS_LOSS_TRANSIENT = -2
  const val FOCUS_LOSS_TRANSIENT_CAN_DUCK = -3

  /** True when the audio mode shows a call owning the mic (M3, T7 own-SCO). */
  fun isModeInterrupted(mode: Int, ownScoActive: Boolean = false): Boolean =
    mode == MODE_IN_CALL || (mode == MODE_IN_COMMUNICATION && !ownScoActive)

  /** True when any interruption signal is active. */
  fun isInterrupted(
    mode: Int,
    clientSilenced: Boolean,
    focusLost: Boolean,
    ownScoActive: Boolean = false
  ): Boolean =
    isModeInterrupted(mode, ownScoActive) || clientSilenced || focusLost

  /**
   * True when an audio-focus change means a call took over. Only a
   * transient loss pauses: a permanent `LOSS` (another app started media)
   * is not an interruption and never latches (B1).
   */
  fun focusChangeInterrupts(change: Int): Boolean =
    change == FOCUS_LOSS_TRANSIENT

  /** Auto-pause fires only while recording, through the user-pause path. */
  fun shouldAutoPause(
    state: String,
    mode: Int,
    clientSilenced: Boolean,
    focusLost: Boolean,
    ownScoActive: Boolean = false
  ): Boolean =
    state == RecordingController.STATE_RECORDING &&
      isInterrupted(mode, clientSilenced, focusLost, ownScoActive)

  /**
   * The call is over while the recorder stays paused for the interruption:
   * every signal clear. The app never resumes on its own; the UI shows
   * «La llamada terminó. Tocá Reanudar».
   */
  fun isInterruptionOver(
    pauseReason: String?,
    mode: Int,
    clientSilenced: Boolean,
    focusLost: Boolean,
    ownScoActive: Boolean = false
  ): Boolean =
    pauseReason == PAUSE_REASON_INTERRUPTION &&
      !isInterrupted(mode, clientSilenced, focusLost, ownScoActive)

  /**
   * Resume is refused only while a live call owns the mic (B2). Stale
   * focus/silenced flags never refuse: resume clears them and re-arms the
   * focus watch, so only the live `AudioManager.mode` decides (B1).
   * T7 S5c: our own SCO communication mode never refuses.
   */
  fun shouldRefuseResume(
    mode: Int,
    clientSilenced: Boolean,
    focusLost: Boolean,
    ownScoActive: Boolean = false
  ): Boolean =
    mode == MODE_IN_CALL || (mode == MODE_IN_COMMUNICATION && !ownScoActive)

  /** True inside the grace window after a user resume (B2). */
  fun isInResumeGrace(nowMs: Long, graceUntilMs: Long): Boolean =
    nowMs < graceUntilMs

  /**
   * F1 snapshot of the session marks for a terminal write: captured
   * before the in-memory list clears, shifted onto the joined timeline
   * (a resumed segment's marks plus [joinMs], like stop()).
   */
  fun snapshotInterruptionMarks(marks: List<Long>, joinMs: Long): List<Long> =
    marks.map { it + joinMs }
}
