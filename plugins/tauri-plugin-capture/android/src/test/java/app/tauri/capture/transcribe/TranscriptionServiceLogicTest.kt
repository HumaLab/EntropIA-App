package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D1/D3/D4: the service exposes the 6 h/day timeout entry points and
 * the stop decision stays pure (stops only when idle and still owning
 * the service).
 */
class TranscriptionServiceLogicTest {

  @Test
  fun `onTimeout overloads exist`() {
    val one = TranscriptionService::class.java.methods.filter {
      it.name == "onTimeout" && it.parameterTypes.size == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType
    }
    val two = TranscriptionService::class.java.methods.filter {
      it.name == "onTimeout" && it.parameterTypes.size == 2 &&
        it.parameterTypes[0] == Int::class.javaPrimitiveType && it.parameterTypes[1] == Int::class.javaPrimitiveType
    }
    assertEquals("missing onTimeout(Int) for API 34 dataSync", 1, one.size)
    assertEquals("missing onTimeout(Int,Int) for API 35 mediaProcessing", 1, two.size)
  }

  @Test
  fun `shouldStopAfterJob stops only when idle and still owner`() {
    assertTrue(shouldStopAfterJob(controllerBusy = false, stillOwner = true))
    assertFalse(shouldStopAfterJob(controllerBusy = true, stillOwner = true))
    assertFalse(shouldStopAfterJob(controllerBusy = false, stillOwner = false))
    assertFalse(shouldStopAfterJob(controllerBusy = true, stillOwner = false))
  }

  @Test
  fun `timeout code is distinct from cancel`() {
    assertEquals("time_limit", TranscriptionErrors.TIME_LIMIT)
    assertEquals("cancelled", TranscriptionErrors.CANCELLED)
    assertTrue(TranscriptionErrors.TIME_LIMIT != TranscriptionErrors.CANCELLED)
  }
}
