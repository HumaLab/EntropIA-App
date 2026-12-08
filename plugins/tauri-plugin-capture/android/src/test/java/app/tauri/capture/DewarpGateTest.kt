package app.tauri.capture

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T58 S4/S8: post-capture dewarps run one at a time through the
 * plugin's single shared gate (L127: three parallel EntropiaDewarp
 * threads plus OCR blew the 251 MB heap with one 2007x2926x4 output
 * bitmap per thread). Concurrent dewarp stages must never overlap;
 * every job still completes with its own result, and a throwing job
 * releases the gate for the next one.
 */
class DewarpGateTest {

  @Test
  fun `concurrent dewarp stages run one at a time and all complete`() {
    val gate = CapturePlugin.dewarpGate
    val jobs = 8
    val inFlight = AtomicInteger(0)
    val maxSeen = AtomicInteger(0)
    val start = CountDownLatch(1)
    val finished = CountDownLatch(jobs)
    val results = ConcurrentHashMap<Int, Int>()
    repeat(jobs) { i ->
      Thread {
        start.await()
        val r = gate.run {
          val cur = inFlight.incrementAndGet()
          maxSeen.updateAndGet { m -> maxOf(m, cur) }
          Thread.sleep(20)
          inFlight.decrementAndGet()
          i * 10
        }
        results[i] = r
        finished.countDown()
      }.apply { isDaemon = true; start() }
    }
    start.countDown()
    assertTrue("all dewarp stages complete", finished.await(30, TimeUnit.SECONDS))
    assertEquals("max observed concurrency", 1, maxSeen.get())
    assertEquals((0 until jobs).associateWith { it * 10 }, results)
  }

  @Test
  fun `a throwing dewarp stage releases the gate for the next one`() {
    val gate = CapturePlugin.dewarpGate
    try {
      gate.run { throw IOException("boom") }
      throw AssertionError("expected the stage to throw")
    } catch (e: IOException) {
      assertEquals("boom", e.message)
    }
    // If the permit leaked, this acquisition would hang: bound it.
    val next = AtomicReference<Int>()
    val t = Thread { next.set(gate.run { 42 }) }.apply { isDaemon = true; start() }
    t.join(10_000)
    assertFalse("gate released after a throwing stage", t.isAlive)
    assertEquals(42, next.get())
  }
}
