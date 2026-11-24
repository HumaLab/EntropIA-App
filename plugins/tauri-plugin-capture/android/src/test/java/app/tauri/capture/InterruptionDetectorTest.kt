package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T6 S5b pure interruption decisions (JVM, no Android imports).
 *
 * A phone/VoIP call steals the microphone while recording: the tick polls
 * `AudioManager.mode` (no `READ_PHONE_STATE` permission needed) and, on
 * API 29+, reads our own `MediaRecorder.activeRecordingConfiguration`
 * for `isClientSilenced`. Only a transient audio-focus loss pauses; a
 * permanent `AUDIOFOCUS_LOSS` (another app started media) never does.
 * Ringing alone never pauses either (M3): only a call that actually owns
 * the mic (`MODE_IN_CALL` / `MODE_IN_COMMUNICATION`).
 */
class InterruptionDetectorTest {

  @Test
  fun `mode constants mirror AudioManager`() {
    assertEquals(android.media.AudioManager.MODE_NORMAL, InterruptionDetector.MODE_NORMAL)
    assertEquals(android.media.AudioManager.MODE_RINGTONE, InterruptionDetector.MODE_RINGTONE)
    assertEquals(android.media.AudioManager.MODE_IN_CALL, InterruptionDetector.MODE_IN_CALL)
    assertEquals(
      android.media.AudioManager.MODE_IN_COMMUNICATION,
      InterruptionDetector.MODE_IN_COMMUNICATION
    )
  }

  @Test
  fun `focus constants mirror AudioManager`() {
    assertEquals(
      android.media.AudioManager.AUDIOFOCUS_GAIN,
      InterruptionDetector.FOCUS_GAIN
    )
    assertEquals(
      android.media.AudioManager.AUDIOFOCUS_LOSS,
      InterruptionDetector.FOCUS_LOSS
    )
    assertEquals(
      android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
      InterruptionDetector.FOCUS_LOSS_TRANSIENT
    )
    assertEquals(
      android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
      InterruptionDetector.FOCUS_LOSS_TRANSIENT_CAN_DUCK
    )
  }

  @Test
  fun `call and voip modes count as interrupted`() {
    assertTrue(InterruptionDetector.isModeInterrupted(InterruptionDetector.MODE_IN_CALL))
    assertTrue(InterruptionDetector.isModeInterrupted(InterruptionDetector.MODE_IN_COMMUNICATION))
  }

  @Test
  fun `ringing alone never interrupts (M3)`() {
    assertFalse(InterruptionDetector.isModeInterrupted(InterruptionDetector.MODE_RINGTONE))
    assertFalse(
      InterruptionDetector.isInterrupted(InterruptionDetector.MODE_RINGTONE, false, false)
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_RECORDING,
        InterruptionDetector.MODE_RINGTONE,
        false,
        false
      )
    )
    // A ringing phone while paused for an interruption reads as "over":
    // ringing never owned the mic.
    assertTrue(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_RINGTONE,
        false,
        false
      )
    )
  }

  @Test
  fun `normal and unknown modes are calm`() {
    assertFalse(InterruptionDetector.isModeInterrupted(InterruptionDetector.MODE_NORMAL))
    assertFalse(InterruptionDetector.isModeInterrupted(-2))
    assertFalse(InterruptionDetector.isModeInterrupted(-1))
    assertFalse(InterruptionDetector.isModeInterrupted(99))
  }

  @Test
  fun `any signal interrupts, calm needs all clear`() {
    assertTrue(InterruptionDetector.isInterrupted(InterruptionDetector.MODE_IN_CALL, false, false))
    assertTrue(
      InterruptionDetector.isInterrupted(InterruptionDetector.MODE_NORMAL, true, false)
    )
    assertTrue(
      InterruptionDetector.isInterrupted(InterruptionDetector.MODE_NORMAL, false, true)
    )
    assertFalse(
      InterruptionDetector.isInterrupted(InterruptionDetector.MODE_NORMAL, false, false)
    )
  }

  @Test
  fun `only a transient focus loss interrupts (B1 permanent loss does not)`() {
    assertTrue(
      InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    )
    assertFalse(InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_LOSS))
    assertFalse(
      InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_LOSS_TRANSIENT_CAN_DUCK)
    )
    assertFalse(InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_GAIN))
  }

  @Test
  fun `auto-pause only fires from recording`() {
    assertTrue(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_RECORDING,
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_PAUSED,
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_IDLE,
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_ERROR,
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldAutoPause(
        RecordingController.STATE_RECORDING,
        InterruptionDetector.MODE_NORMAL,
        false,
        false
      )
    )
  }

  @Test
  fun `interruption is over only for an interrupted pause with every signal clear`() {
    assertTrue(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_NORMAL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_NORMAL,
        true,
        false
      )
    )
    assertFalse(
      InterruptionDetector.isInterruptionOver(
        InterruptionDetector.PAUSE_REASON_INTERRUPTION,
        InterruptionDetector.MODE_NORMAL,
        false,
        true
      )
    )
    // A user pause is never an interruption, whatever the signals say.
    assertFalse(
      InterruptionDetector.isInterruptionOver(
        null,
        InterruptionDetector.MODE_NORMAL,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.isInterruptionOver(
        "other",
        InterruptionDetector.MODE_NORMAL,
        false,
        false
      )
    )
  }

  @Test
  fun `resume is refused only by a live call mode (B1, B2)`() {
    assertTrue(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_IN_CALL,
        false,
        false
      )
    )
    assertTrue(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_IN_COMMUNICATION,
        false,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_NORMAL,
        false,
        false
      )
    )
    // Stale flags never refuse: resume clears them and re-arms focus.
    assertFalse(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_NORMAL,
        false,
        true
      )
    )
    assertFalse(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_NORMAL,
        true,
        false
      )
    )
    assertFalse(
      InterruptionDetector.shouldRefuseResume(
        InterruptionDetector.MODE_RINGTONE,
        false,
        false
      )
    )
  }

  @Test
  fun `resume grace covers only the window after a user resume (B2)`() {
    assertTrue(InterruptionDetector.isInResumeGrace(1_000L, 5_000L))
    assertFalse(InterruptionDetector.isInResumeGrace(5_000L, 5_000L))
    assertFalse(InterruptionDetector.isInResumeGrace(6_000L, 5_000L))
    assertFalse(InterruptionDetector.isInResumeGrace(0L, 0L))
  }

  @Test
  fun `pause reason is the contract string`() {
    assertEquals("interruption", InterruptionDetector.PAUSE_REASON_INTERRUPTION)
  }

  @Test
  fun `snapshot shifts a resumed segment onto the joined timeline (F1)`() {
    assertEquals(
      listOf(6_000L, 6_500L),
      InterruptionDetector.snapshotInterruptionMarks(listOf(1_000L, 1_500L), 5_000L)
    )
  }

  @Test
  fun `snapshot without a join keeps the segment timeline (F1)`() {
    assertEquals(
      listOf(1_000L),
      InterruptionDetector.snapshotInterruptionMarks(listOf(1_000L), 0L)
    )
    assertTrue(InterruptionDetector.snapshotInterruptionMarks(emptyList(), 5_000L).isEmpty())
  }
}
