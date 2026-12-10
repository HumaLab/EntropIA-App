package app.tauri.capture

import org.junit.Assert.*
import org.junit.Test

/**
 * I7 S10/S12/S13 camera chrome state (pure, JVM-tested): the armed
 * delete window (5 s, visible countdown + progress) and its labels.
 * RED: `CameraChrome` does not exist yet.
 */
class CameraChromeTest {
  @Test
  fun armedExpiresAfterFiveSeconds() {
    val chrome = CameraChrome()
    assertFalse(chrome.isArmed(nowMs = 0L))
    chrome.arm(nowMs = 1_000L)
    assertTrue(chrome.isArmed(nowMs = 1_000L))
    assertTrue(chrome.isArmed(nowMs = 5_999L))
    assertFalse(chrome.isArmed(nowMs = 6_000L))
  }

  @Test
  fun disarmClosesTheWindowEarly() {
    val chrome = CameraChrome()
    chrome.arm(nowMs = 0L)
    chrome.disarm()
    assertFalse(chrome.isArmed(nowMs = 1_000L))
  }

  @Test
  fun countdownTicksFiveToOne() {
    val chrome = CameraChrome()
    chrome.arm(nowMs = 0L)
    assertEquals(5, chrome.remainingSeconds(nowMs = 0L))
    assertEquals(5, chrome.remainingSeconds(nowMs = 999L))
    assertEquals(4, chrome.remainingSeconds(nowMs = 1_000L))
    assertEquals(1, chrome.remainingSeconds(nowMs = 4_001L))
    assertEquals(1, chrome.remainingSeconds(nowMs = 4_999L))
    assertEquals(0, chrome.remainingSeconds(nowMs = 5_000L))
  }

  @Test
  fun progressDrainsToZero() {
    val chrome = CameraChrome()
    chrome.arm(nowMs = 0L)
    assertEquals(1f, chrome.progress(nowMs = 0L), 0.001f)
    assertEquals(0.5f, chrome.progress(nowMs = 2_500L), 0.001f)
    assertEquals(0f, chrome.progress(nowMs = 5_000L), 0.001f)
    assertEquals(0f, chrome.progress(nowMs = 9_000L), 0.001f)
  }

  @Test
  fun reArmRestartsTheWindow() {
    val chrome = CameraChrome()
    chrome.arm(nowMs = 0L)
    chrome.arm(nowMs = 4_000L)
    assertTrue(chrome.isArmed(nowMs = 8_999L))
    assertFalse(chrome.isArmed(nowMs = 9_000L))
  }
}
