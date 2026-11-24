package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2 pure SCO-wait decisions (JVM, no Android imports).
 *
 * API 31+: after `setCommunicationDevice`, the recorder waits (off the
 * main thread) up to 3 s for `getCommunicationDevice().id` to match;
 * below 31 it waits up to 5 s for SCO_AUDIO_STATE_CONNECTED. A timeout
 * clears the route and falls back to the built-in mic.
 */
class ScoWaitTest {

  @Test
  fun `communication device matches by id`() {
    assertTrue(ScoWait.isCommunicationReady(7, 7))
    assertFalse(ScoWait.isCommunicationReady(15, 7))
    assertFalse(ScoWait.isCommunicationReady(null, 7))
  }

  @Test
  fun `only connected counts as sco up`() {
    assertTrue(ScoWait.isScoConnected(ScoWait.SCO_STATE_CONNECTED))
    assertFalse(ScoWait.isScoConnected(ScoWait.SCO_STATE_CONNECTING))
    assertFalse(ScoWait.isScoConnected(ScoWait.SCO_STATE_DISCONNECTED))
    assertFalse(ScoWait.isScoConnected(ScoWait.SCO_STATE_ERROR))
  }

  @Test
  fun `timeout fires at the deadline`() {
    assertFalse(ScoWait.hasTimedOut(1_000L, 3_999L, ScoWait.COMM_TIMEOUT_MS))
    assertTrue(ScoWait.hasTimedOut(1_000L, 4_000L, ScoWait.COMM_TIMEOUT_MS))
    assertFalse(ScoWait.hasTimedOut(1_000L, 5_999L, ScoWait.SCO_TIMEOUT_MS))
    assertTrue(ScoWait.hasTimedOut(1_000L, 6_000L, ScoWait.SCO_TIMEOUT_MS))
  }

  @Test
  fun `timeout without readiness falls back`() {
    assertTrue(ScoWait.shouldFallbackOnTimeout(timedOut = true, ready = false))
    assertFalse(ScoWait.shouldFallbackOnTimeout(timedOut = true, ready = true))
    assertFalse(ScoWait.shouldFallbackOnTimeout(timedOut = false, ready = false))
  }

  @Test
  fun `constants mirror AudioManager`() {
    assert(android.media.AudioManager.SCO_AUDIO_STATE_CONNECTED == ScoWait.SCO_STATE_CONNECTED)
    assert(android.media.AudioManager.SCO_AUDIO_STATE_DISCONNECTED == ScoWait.SCO_STATE_DISCONNECTED)
  }

  @Test
  fun `resume refuses while the BT wait is in flight`() {
    assertFalse(ScoWait.canBeginResume(isStarting = true, state = "idle"))
    assertFalse(ScoWait.canBeginResume(isStarting = true, state = "recording"))
    assertFalse(ScoWait.canBeginResume(isStarting = true, state = "paused"))
  }

  @Test
  fun `resume refuses while another recording is active`() {
    assertFalse(ScoWait.canBeginResume(isStarting = false, state = "recording"))
    assertFalse(ScoWait.canBeginResume(isStarting = false, state = "paused"))
  }

  @Test
  fun `resume proceeds only when idle and no BT wait`() {
    assertTrue(ScoWait.canBeginResume(isStarting = false, state = "idle"))
    // ERROR clears through resetError on the resume path, like start().
    assertTrue(ScoWait.canBeginResume(isStarting = false, state = "error"))
  }

  @Test
  fun `bt connecting message is the exact Spanish rejection`() {
    assertEquals(
      "Se está conectando el micrófono; esperá unos segundos y probá de nuevo",
      ScoWait.RESUME_BT_CONNECTING_ES
    )
  }
}
