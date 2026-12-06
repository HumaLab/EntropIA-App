package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T16 S5c: pins the plugin wiring protocol owned by [StartGate].
 * `doStartRecording` and `doResumeInterrupted` shared the inline
 * "reserve with the joint snapshot -> pre-intent work -> release unless
 * the intent was sent" sequence with no test; a regression reverting
 * either call site to loose reads (or dropping the release) failed no
 * test. The gate centralizes that sequence without Android imports.
 */
class StartGateTest {
  private fun idle(): StartSnapshot =
    StartSnapshot("idle", isStarting = false, isStopping = false)

  @Test
  fun `refuses a live recording without running body and leaves the reservation free`() {
    val r = StartReservation()
    var bodyRan = false
    var rejected: String? = null
    StartGate.run(
      r,
      { StartSnapshot("recording", isStarting = false, isStopping = false) },
      { rejected = it },
      { bodyRan = true; true },
    )
    assertEquals(RecordingStartGuard.ACTIVE_START_ES, rejected)
    assertEquals("Ya hay una grabación activa", rejected)
    assertFalse(bodyRan)
    // The refusal took nothing: a normal snapshot reserves afterwards.
    assertNull(r.tryReserve(::idle))
  }

  @Test
  fun `refuses the Bluetooth wait with the exact message without running body`() {
    val r = StartReservation()
    var bodyRan = false
    var rejected: String? = null
    StartGate.run(
      r,
      { StartSnapshot("idle", isStarting = true, isStopping = false) },
      { rejected = it },
      { bodyRan = true; true },
    )
    assertEquals(ScoWait.RESUME_BT_CONNECTING_ES, rejected)
    assertEquals(
      "Se está conectando el micrófono; esperá unos segundos y probá de nuevo",
      rejected,
    )
    assertFalse(bodyRan)
    assertNull(r.tryReserve(::idle))
  }

  @Test
  fun `refuses a finalizing stop with the exact message without running body`() {
    val r = StartReservation()
    var bodyRan = false
    var rejected: String? = null
    StartGate.run(
      r,
      { StartSnapshot("idle", isStarting = false, isStopping = true) },
      { rejected = it },
      { bodyRan = true; true },
    )
    assertEquals(RecordingStartGuard.STOPPING_ES, rejected)
    assertEquals(
      "Se está cerrando la grabación; probá de nuevo en unos segundos",
      rejected,
    )
    assertFalse(bodyRan)
    assertNull(r.tryReserve(::idle))
  }

  @Test
  fun `runs body only while holding the reservation`() {
    val r = StartReservation()
    var heldDuringBody = false
    var rejected: String? = null
    StartGate.run(
      r,
      ::idle,
      { rejected = it },
      {
        // A second reserve while the body runs must refuse: the gate
        // holds the reservation across the pre-intent work.
        heldDuringBody =
          r.tryReserve(::idle) == RecordingStartGuard.ACTIVE_START_ES
        true
      },
    )
    assertNull(rejected)
    assertTrue(heldDuringBody)
    // Body reported the intent sent: the service releases later.
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      r.tryReserve(::idle),
    )
    r.release()
  }

  @Test
  fun `releases when body returns false`() {
    val r = StartReservation()
    var rejected: String? = null
    StartGate.run(
      r,
      ::idle,
      { rejected = it },
      { false },
    )
    assertNull(rejected)
    assertNull(r.tryReserve(::idle))
  }

  @Test
  fun `releases and rethrows when body throws`() {
    val r = StartReservation()
    var rejected: String? = null
    try {
      StartGate.run(
        r,
        ::idle,
        { rejected = it },
        { throw RuntimeException("boom") },
      )
      fail("expected body exception")
    } catch (e: RuntimeException) {
      assertEquals("boom", e.message)
    }
    assertNull(rejected)
    assertNull(r.tryReserve(::idle))
  }

  @Test
  fun `does not read the snapshot while a reservation is held`() {
    val r = StartReservation()
    assertNull(r.tryReserve(::idle))
    var calls = 0
    var bodyRan = false
    var rejected: String? = null
    StartGate.run(
      r,
      { calls++; idle() },
      { rejected = it },
      { bodyRan = true; true },
    )
    assertEquals(0, calls)
    assertEquals(RecordingStartGuard.ACTIVE_START_ES, rejected)
    assertFalse(bodyRan)
    // A refusal must not free someone else's reservation.
    assertEquals(RecordingStartGuard.ACTIVE_START_ES, r.tryReserve(::idle))
    r.release()
  }
}
