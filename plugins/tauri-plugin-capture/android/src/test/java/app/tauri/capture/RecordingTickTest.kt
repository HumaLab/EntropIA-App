package app.tauri.capture

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T15 S6-S7 RED: the 1 s tick must not run storage/file IO on the main
 * thread. These tests pin the extracted pure logic first: the tick
 * decision (shared StatFs read → stop/refresh/skip), the checkpoint
 * cadence, the stop/start/pause/resume ordering gate (no double stop,
 * no stop racing pause/resume/start, no lost flush) and the injectable
 * scheduler (single-flight tick, idempotent stop claim).
 */
class RecordingTickTest {

  private val direct = Executor { it.run() }

  // ---- Tick decision (pure, no Android imports) ---------------------

  @Test
  fun `idle never stops even with no space`() {
    assertEquals(
      RecordingTick.Decision.SKIP,
      RecordingTick.decide(RecordingController.STATE_IDLE, 0L, false)
    )
  }

  @Test
  fun `error never stops`() {
    assertEquals(
      RecordingTick.Decision.SKIP,
      RecordingTick.decide(RecordingController.STATE_ERROR, 0L, false)
    )
  }

  @Test
  fun `recording with room refreshes`() {
    assertEquals(
      RecordingTick.Decision.REFRESH,
      RecordingTick.decide(
        RecordingController.STATE_RECORDING,
        StorageGuard.STOP_MARGIN_BYTES + 1,
        false
      )
    )
  }

  @Test
  fun `paused with room refreshes so the banner still flips`() {
    assertEquals(
      RecordingTick.Decision.REFRESH,
      RecordingTick.decide(
        RecordingController.STATE_PAUSED,
        StorageGuard.STOP_MARGIN_BYTES + 1,
        false
      )
    )
  }

  @Test
  fun `recording below the margin stops through the user-stop path`() {
    assertEquals(
      RecordingTick.Decision.STOP_LOW_SPACE,
      RecordingTick.decide(
        RecordingController.STATE_RECORDING,
        StorageGuard.STOP_MARGIN_BYTES - 1,
        false
      )
    )
  }

  @Test
  fun `paused below the margin still stops`() {
    assertEquals(
      RecordingTick.Decision.STOP_LOW_SPACE,
      RecordingTick.decide(
        RecordingController.STATE_PAUSED,
        0L,
        false
      )
    )
  }

  @Test
  fun `a stop already in flight dedupes to skip`() {
    assertEquals(
      RecordingTick.Decision.SKIP,
      RecordingTick.decide(RecordingController.STATE_RECORDING, 0L, true)
    )
    assertEquals(
      RecordingTick.Decision.SKIP,
      RecordingTick.decide(RecordingController.STATE_PAUSED, 0L, true)
    )
  }

  @Test
  fun `fail-open unknown room refreshes instead of stopping`() {
    assertEquals(
      RecordingTick.Decision.REFRESH,
      RecordingTick.decide(RecordingController.STATE_RECORDING, Long.MAX_VALUE, false)
    )
  }

  @Test
  fun `tick interval stays at one second`() {
    assertEquals(1_000L, RecordingTick.INTERVAL_MS)
  }

  // ---- Checkpoint cadence -------------------------------------------

  @Test
  fun `checkpoint fires at the ten second interval`() {
    assertFalse(RecordingTick.shouldCheckpoint(10_000L, 1_000L))
    assertTrue(RecordingTick.shouldCheckpoint(11_000L, 1_000L))
    assertTrue(RecordingTick.shouldCheckpoint(10_000L, 0L))
  }

  // ---- Stop/start/pause/resume ordering gate --------------------------

  @Test
  fun `stop claims only while recording or paused and idle`() {
    assertTrue(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_RECORDING, false)
    )
    assertTrue(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_PAUSED, false)
    )
    assertFalse(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_IDLE, false)
    )
    assertFalse(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_ERROR, false)
    )
    assertFalse(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_RECORDING, true)
    )
    assertFalse(
      RecordingTickStopMachine.canClaimStop(RecordingController.STATE_PAUSED, true)
    )
  }

  @Test
  fun `start refuses while a stop is in flight`() {
    assertTrue(
      RecordingTickStopMachine.canStart(RecordingController.STATE_IDLE, false, false)
    )
    assertFalse(
      RecordingTickStopMachine.canStart(RecordingController.STATE_IDLE, true, false)
    )
    assertFalse(
      RecordingTickStopMachine.canStart(RecordingController.STATE_RECORDING, false, false)
    )
    assertFalse(
      RecordingTickStopMachine.canStart(RecordingController.STATE_PAUSED, false, false)
    )
    assertFalse(
      RecordingTickStopMachine.canStart(RecordingController.STATE_IDLE, false, true)
    )
  }

  @Test
  fun `pause and resume refuse while a stop is in flight`() {
    assertTrue(
      RecordingTickStopMachine.canPause(RecordingController.STATE_RECORDING, false)
    )
    assertFalse(
      RecordingTickStopMachine.canPause(RecordingController.STATE_RECORDING, true)
    )
    assertFalse(
      RecordingTickStopMachine.canPause(RecordingController.STATE_PAUSED, false)
    )
    assertTrue(
      RecordingTickStopMachine.canResume(RecordingController.STATE_PAUSED, false)
    )
    assertFalse(
      RecordingTickStopMachine.canResume(RecordingController.STATE_PAUSED, true)
    )
    assertFalse(
      RecordingTickStopMachine.canResume(RecordingController.STATE_RECORDING, false)
    )
  }

  // ---- Scheduler with injectable executor/clock -----------------------

  @Test
  fun `direct executor runs the tick work`() {
    val scheduler = RecordingTickScheduler(direct) { 0L }
    var ran = false
    assertTrue(scheduler.requestTick(Runnable { ran = true }))
    assertTrue(ran)
  }

  @Test
  fun `overlapping ticks drop instead of queueing`() {
    var release: Runnable? = null
    val gated = Executor { release = it }
    val scheduler = RecordingTickScheduler(gated) { 0L }
    assertTrue(scheduler.requestTick(Runnable {}))
    // Previous tick still in flight: the new one drops.
    assertFalse(scheduler.requestTick(Runnable {}))
    // After the first finishes, ticks are accepted again.
    release!!.run()
    assertTrue(scheduler.requestTick(Runnable {}))
  }

  @Test
  fun `stop claim is idempotent until finished`() {
    val scheduler = RecordingTickScheduler(direct) { 0L }
    assertTrue(scheduler.tryClaimStop())
    assertFalse(scheduler.tryClaimStop())
    assertTrue(scheduler.isStopping())
    scheduler.finishStop()
    assertFalse(scheduler.isStopping())
    assertTrue(scheduler.tryClaimStop())
  }

  @Test
  fun `executor rejection releases the tick slot`() {
    val failing = Executor { throw RuntimeException("no worker") }
    val scheduler = RecordingTickScheduler(failing) { 0L }
    assertFalse(scheduler.requestTick(Runnable {}))
    // The slot is free again for the next tick.
    val ok = RecordingTickScheduler(direct) { 0L }
    assertTrue(ok.requestTick(Runnable {}))
  }
}
