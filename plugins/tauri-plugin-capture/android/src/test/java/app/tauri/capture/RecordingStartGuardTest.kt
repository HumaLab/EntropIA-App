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
 *
 * T15 S5c: a start arriving while a stop still finalizes the previous
 * file must also refuse (with the stopping message) instead of
 * reserving and resolving success before `start()` rejects it.
 */
class RecordingStartGuardTest {
  @Test
  fun `refuses while recording or paused`() {
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("recording", isStarting = false, isStopping = false),
    )
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("paused", isStarting = false, isStopping = false),
    )
  }

  @Test
  fun `refuses during the Bluetooth wait instead of reusing the pending path`() {
    // JD-A-004: the pending path belongs to the first caller; a second
    // start (possibly another interview) never receives it.
    assertEquals(
      ScoWait.RESUME_BT_CONNECTING_ES,
      RecordingStartGuard.refuseStart("idle", isStarting = true, isStopping = false),
    )
  }

  @Test
  fun `allows a new start from idle or error with no wait in flight`() {
    assertNull(RecordingStartGuard.refuseStart("idle", isStarting = false, isStopping = false))
    assertNull(RecordingStartGuard.refuseStart("error", isStarting = false, isStopping = false))
  }

  @Test
  fun `rejection message is the mapped backend literal`() {
    assertEquals("Ya hay una grabación activa", RecordingStartGuard.ACTIVE_START_ES)
  }

  @Test
  fun `refuses when a stop is finalizing`() {
    assertEquals(
      RecordingStartGuard.STOPPING_ES,
      RecordingStartGuard.refuseStart("idle", isStarting = false, isStopping = true),
    )
    assertEquals(
      "Se está cerrando la grabación; probá de nuevo en unos segundos",
      RecordingStartGuard.STOPPING_ES,
    )
  }

  @Test
  fun `keeps the existing precedence over a finalizing stop`() {
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("recording", isStarting = false, isStopping = true),
    )
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      RecordingStartGuard.refuseStart("paused", isStarting = false, isStopping = true),
    )
    assertEquals(
      ScoWait.RESUME_BT_CONNECTING_ES,
      RecordingStartGuard.refuseStart("idle", isStarting = true, isStopping = true),
    )
  }
}
