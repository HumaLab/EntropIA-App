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

  // Same shape as flattenDerived's `?: return null` fallbacks: a
  // non-local return from inside the gated block.
  private fun earlyReturn(gate: app.tauri.capture.ml.DewarpGate): Int? {
    gate.run { return null }
  }

  @Test
  fun `an early return from a dewarp stage releases the gate`() {
    val gate = CapturePlugin.dewarpGate
    assertEquals(null, earlyReturn(gate))
    val next = AtomicReference<Int>()
    val t = Thread { next.set(gate.run { 7 }) }.apply { isDaemon = true; start() }
    t.join(10_000)
    assertFalse("gate released after an early return", t.isAlive)
    assertEquals(7, next.get())
  }

  @Test
  fun `flattenDerived is the single dewarp entry point and runs inside the gate`() {
    val src = listOf(
      java.io.File("src/main/java/app/tauri/capture/CapturePlugin.kt"),
      java.io.File("../src/main/java/app/tauri/capture/CapturePlugin.kt"),
    ).first { it.exists() }.readText()
    val calls = Regex("""(?<!fun )\bflattenDerived\(""").findAll(src).count()
    assertEquals("one call site of flattenDerived", 1, calls)
    val body = src.substring(src.indexOf("fun flattenDerived("))
    val head = body.substring(0, body.indexOf("dewarpGate.run").takeIf { it >= 0 } ?: body.length)
    assertTrue("flattenDerived wraps its work in dewarpGate.run", body.contains("dewarpGate.run"))
    assertFalse("no work before the gate", head.contains("decodeWorkingPixels"))
  }
}
