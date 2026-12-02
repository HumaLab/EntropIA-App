package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T31 S6/S7 session-bound audio focus (JVM, no Android imports).
 *
 * S22 0.1.19 device log: recording 1 requested transient focus and never
 * released it (its stale listener was still registered when recording 2
 * requested focus, so the system dispatched `onAudioFocusChange(-2)` to
 * the STALE listener and recording 2 auto-paused 1 s after starting).
 * The seam under test is [RecordingFocusManager] with an injectable
 * [FocusBackend]: production binds one `AudioManager` per session and
 * abandons with the SAME request object on every exit path.
 */
class RecordingFocusTest {

  private class FakeBackend : FocusBackend {
    val listeners = mutableListOf<(Int) -> Unit>()
    val handles = mutableListOf<Any>()
    val abandoned = mutableListOf<Any?>()
    var failAbandon = false

    override fun requestFocus(onChange: (Int) -> Unit): Any? {
      val handle = Any()
      listeners.add(onChange)
      handles.add(handle)
      return handle
    }

    override fun abandonFocus(handle: Any?) {
      if (failAbandon) throw RuntimeException("backend down")
      abandoned.add(handle)
    }
  }

  private class Sink {
    val events = mutableListOf<Pair<Long, Int>>()
  }

  private fun managerWith(backend: FakeBackend, sink: Sink): RecordingFocusManager {
    val manager = RecordingFocusManager()
    manager.backend = backend
    manager.onSessionFocusChange = { session, change -> sink.events.add(session to change) }
    return manager
  }

  @Test
  fun `stop abandons focus with the same request object`() {
    val backend = FakeBackend()
    val manager = managerWith(backend, Sink())
    manager.startSession()
    val handle = backend.handles.single()
    manager.endSession()
    assertEquals(listOf(handle), backend.abandoned)
    assertSame(handle, backend.abandoned.single())
  }

  @Test
  fun `a LOSS delivered to a previous session listener never pauses the current session`() {
    val backend = FakeBackend()
    val sink = Sink()
    val manager = managerWith(backend, sink)
    manager.startSession()
    val stale = backend.listeners.single()
    val current = manager.startSession()
    // The stale listener (recording 1) fires TRANSIENT after recording 2
    // owns the session: no focus event may reach the current session.
    stale(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    assertTrue(sink.events.isEmpty())
    assertEquals(current, manager.currentSession)
  }

  @Test
  fun `two consecutive sessions - the second keeps recording when the first receives TRANSIENT`() {
    val backend = FakeBackend()
    val sink = Sink()
    val manager = managerWith(backend, sink)
    val first = manager.startSession()
    val stale = backend.listeners.single()
    val second = manager.startSession()
    // One focus request per session: starting the second abandons the first.
    assertEquals(listOf(backend.handles[0]), backend.abandoned)
    // The stale callback is ignored, the live one still interrupts.
    stale(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    assertTrue(sink.events.isEmpty())
    backend.listeners[1](InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    assertEquals(listOf(second to InterruptionDetector.FOCUS_LOSS_TRANSIENT), sink.events)
    assertEquals(second, manager.currentSession)
    assertTrue(second != first)
  }

  @Test
  fun `failure and destroy paths abandon focus exactly once`() {
    val backend = FakeBackend()
    val manager = managerWith(backend, Sink())
    manager.startSession()
    val handle = backend.handles.single()
    // stop(), failure and service-destroy all funnel into endSession().
    manager.endSession()
    manager.endSession()
    assertEquals(listOf(handle), backend.abandoned)
    assertEquals(-1L, manager.currentSession)
  }

  @Test
  fun `an abandon failure never breaks the teardown`() {
    val backend = FakeBackend()
    backend.failAbandon = true
    val manager = managerWith(backend, Sink())
    manager.startSession()
    // Must not throw: a failing AudioService must not wedge stop().
    manager.endSession()
    assertEquals(-1L, manager.currentSession)
  }

  @Test
  fun `real TRANSIENT loss on the current session still interrupts (existing behaviour)`() {
    val backend = FakeBackend()
    val sink = Sink()
    val manager = managerWith(backend, sink)
    val session = manager.startSession()
    backend.listeners.single()(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    assertEquals(listOf(session to InterruptionDetector.FOCUS_LOSS_TRANSIENT), sink.events)
    // The controller still decides through the same rule the tick guards
    // keep pinning: only a transient loss pauses.
    assertTrue(
      InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    )
  }

  @Test
  fun `GAIN on the current session is forwarded so the latch can clear`() {
    val backend = FakeBackend()
    val sink = Sink()
    val manager = managerWith(backend, sink)
    val session = manager.startSession()
    backend.listeners.single()(InterruptionDetector.FOCUS_LOSS_TRANSIENT)
    backend.listeners.single()(InterruptionDetector.FOCUS_GAIN)
    assertEquals(
      listOf(
        session to InterruptionDetector.FOCUS_LOSS_TRANSIENT,
        session to InterruptionDetector.FOCUS_GAIN
      ),
      sink.events
    )
  }

  @Test
  fun `permanent LOSS reaches the live session but is not an interruption`() {
    val backend = FakeBackend()
    val sink = Sink()
    val manager = managerWith(backend, sink)
    val session = manager.startSession()
    backend.listeners.single()(InterruptionDetector.FOCUS_LOSS)
    assertEquals(listOf(session to InterruptionDetector.FOCUS_LOSS), sink.events)
    assertTrue(!InterruptionDetector.focusChangeInterrupts(InterruptionDetector.FOCUS_LOSS))
  }
}
