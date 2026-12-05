package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * L20 R3-002: the plugin used to check the recorder with two loose reads
 * and resolve success right after queueing the start intent. A second
 * start or resume between that check and the service handling the intent
 * could arm a Bluetooth wait, so the service dropped the resume while the
 * UI had already been told it continued. A start is now reserved in one
 * synchronized step and released only after the service ran `start()`.
 */
class StartReservationTest {
  @Test
  fun `a second start is refused while the first is still queued`() {
    val r = StartReservation()
    assertNull(r.tryReserve { "idle" to false })
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      r.tryReserve { "idle" to false },
    )
  }

  @Test
  fun `a start is allowed again once the queued one was handled`() {
    val r = StartReservation()
    assertNull(r.tryReserve { "idle" to false })
    r.release()
    assertNull(r.tryReserve { "idle" to false })
  }

  @Test
  fun `keeps the existing refusals and does not reserve on them`() {
    val r = StartReservation()
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      r.tryReserve { "recording" to false },
    )
    assertEquals(
      RecordingStartGuard.ACTIVE_START_ES,
      r.tryReserve { "paused" to false },
    )
    assertEquals(
      ScoWait.RESUME_BT_CONNECTING_ES,
      r.tryReserve { "idle" to true },
    )
    // None of the refusals took the reservation.
    assertNull(r.tryReserve { "error" to false })
  }

  @Test
  fun `reads the state under the lock, after the previous holder released`() {
    // Verifier advisory on T14: a snapshot taken before the lock could be
    // stale (another start completed its round trip in between).
    val r = StartReservation()
    var live = "idle"
    assertNull(r.tryReserve { live to false })
    live = "recording" // the service's start() fixed the state, then released
    r.release()
    assertEquals(RecordingStartGuard.ACTIVE_START_ES, r.tryReserve { live to false })
  }

  @Test
  fun `does not read the snapshot while a reservation is held`() {
    val r = StartReservation()
    assertNull(r.tryReserve { "idle" to false })
    var calls = 0
    r.tryReserve { calls++; "idle" to false }
    assertEquals(0, calls)
  }

  @Test
  fun `concurrent starts get exactly one reservation`() {
    val r = StartReservation()
    val threads = 16
    val pool = Executors.newFixedThreadPool(threads)
    val go = CountDownLatch(1)
    val granted = AtomicInteger()
    val refused = AtomicInteger()
    repeat(threads) {
      pool.execute {
        go.await()
        if (r.tryReserve { "idle" to false } == null) {
          granted.incrementAndGet()
        } else {
          refused.incrementAndGet()
        }
      }
    }
    go.countDown()
    pool.shutdown()
    pool.awaitTermination(10, TimeUnit.SECONDS)
    assertEquals(1, granted.get())
    assertEquals(threads - 1, refused.get())
  }
}
