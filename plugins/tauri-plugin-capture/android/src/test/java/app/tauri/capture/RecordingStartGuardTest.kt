package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * T32 S6: a start while another recording is live — or while a start's
 * Bluetooth wait is still in flight — must refuse instead of resolving
 * the existing path into the new caller. The plugin has no caller
 * identity, so any second start is refused; the first caller already
 * holds its path.
 */
class RecordingStartGuardTest {
  @Test
  fun `refuses while recording or paused`() {
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("recording", isStarting = false),
    )
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("paused", isStarting = false),
    )
  }

  @Test
  fun `refuses during the Bluetooth wait instead of reusing the pending path`() {
    // JD-A-004: the pending path belongs to the first caller; a second
    // start (possibly another interview) never receives it.
    assertEquals(
      ScoWait.RESUME_BT_CONNECTING_ES,
      RecordingStartGuard.refuseStart("idle", isStarting = true),
    )
  }

  @Test
  fun `allows a new start from idle or error with no wait in flight`() {
    assertNull(RecordingStartGuard.refuseStart("idle", isStarting = false))
    assertNull(RecordingStartGuard.refuseStart("error", isStarting = false))
  }

  @Test
  fun `rejection message is the mapped backend literal`() {
    assertEquals("Ya hay una grabación activa", RecordingStartGuard.ACTIVE_START_ES)
  }
}
