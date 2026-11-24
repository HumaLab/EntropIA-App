package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R1/R3 follow-up decisions for the BT wait (JVM, no Android imports).
 *
 * R1: a stale wait (superseded generation) stands down WITHOUT touching
 * btStarting or the route — stop() already cleared them for the newer
 * start, which owns both now.
 * R3: a second start while the wait is in flight reuses the pending path
 * instead of creating a new file.
 */
class BtWaitLifecycleTest {

  @Test
  fun `stale gen stands down, current gen proceeds`() {
    assertTrue(ScoWait.shouldStandDown(gen = 5L, startGen = 6L))
    assertFalse(ScoWait.shouldStandDown(gen = 6L, startGen = 6L))
  }

  @Test
  fun `second start during the wait reuses the pending path`() {
    assertEquals(
      "/x/a.aac",
      ScoWait.pendingPathForStart(isStarting = true, pendingPath = "/x/a.aac")
    )
    // No pending path (should not happen while starting) → proceed.
    assertNull(ScoWait.pendingPathForStart(isStarting = true, pendingPath = null))
    // Not starting → the normal flow decides, never this helper.
    assertNull(ScoWait.pendingPathForStart(isStarting = false, pendingPath = "/x/a.aac"))
  }
}
