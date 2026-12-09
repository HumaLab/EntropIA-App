package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 S6 (REG-001, S4): pure ownership for TranscriptionService.
 * RED: ServiceOwnership does not exist yet; these must fail to compile
 * until the fix lands.
 */
class ServiceOwnershipTest {

  @Test
  fun `claim accepts first start and sets launching`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    assertTrue(o.isOwner(10))
    assertTrue(o.launchingForTest())
    assertEquals(10, o.latestForTest())
  }

  @Test
  fun `claim refuses while busy and keeps owner`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    assertFalse(o.claim(11, busy = true))
    assertTrue(o.isOwner(10))
    assertFalse(o.isOwner(11))
    // Latest still advances so the terminal stop covers the refused id.
    assertEquals(11, o.latestForTest())
  }

  @Test
  fun `claim refuses while launching and keeps owner`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    // launching still true: controller.start has not returned yet.
    assertFalse(o.claim(11, busy = false))
    assertTrue(o.isOwner(10))
  }

  @Test
  fun `start during finish window takes over and is not refused`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    // Old job done, controller idle, old worker has not released yet.
    assertTrue(o.claim(11, busy = false))
    assertTrue(o.isOwner(11))
    // Old worker's terminal release then skips (takeover wins).
    assertNull(o.release(10, busy = false))
    // New job still owns; its release stops by the latest id.
    assertEquals(11, o.release(11, busy = false))
  }

  @Test
  fun `release stops by latest id so newer queued start survives`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    // A newer start (e.g. CANCEL) was delivered after the owner.
    o.noteStart(11)
    assertEquals(11, o.release(10, busy = false))
    assertFalse(o.hasOwner())
  }

  @Test
  fun `cancel as latest id still lets the idle service stop`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    o.noteStart(11) // ACTION_CANCEL becomes the latest start id.
    val stopId = o.release(10, busy = false)
    assertNotNull(stopId)
    assertEquals(11, stopId)
  }

  @Test
  fun `refused start keeps ownership and latest advances`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    // Service must not touch notifyLang on this path; ownership stays.
    assertFalse(o.claim(11, busy = true))
    assertTrue(o.isOwner(10))
    assertEquals(11, o.latestForTest())
  }

  @Test
  fun `release works on the failed-launch path`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    // Store/startForeground failed before controller.start: still launching.
    assertTrue(o.launchingForTest())
    val stopId = o.release(10, busy = false)
    assertNotNull(stopId)
    assertEquals(10, stopId)
    assertFalse(o.hasOwner())
    assertFalse(o.launchingForTest())
  }

  @Test
  fun `busy release clears owner without stopping`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    o.launched()
    assertNull(o.release(10, busy = true))
    assertFalse(o.hasOwner())
  }

  @Test
  fun `timeout always yields a stop id`() {
    val o = ServiceOwnership()
    // Idle, never started: still yields the timeout id.
    assertEquals(7, o.timeoutStopId(7))
    assertTrue(o.claim(10, busy = false))
    o.launched()
    // Owner mismatch or idle: still yields an id (latest here).
    o.noteStart(11)
    assertEquals(11, o.timeoutStopId(99))
    assertEquals(11, o.timeoutStopId(10))
  }

  @Test
  fun `launched clears launching so takeover can proceed`() {
    val o = ServiceOwnership()
    assertTrue(o.claim(10, busy = false))
    assertFalse(o.claim(11, busy = false))
    o.launched()
    // Controller still idle after start returned refused/models-missing:
    // launching cleared, but owner still held so a new start takes over.
    assertTrue(o.claim(12, busy = false))
    assertTrue(o.isOwner(12))
  }
}
