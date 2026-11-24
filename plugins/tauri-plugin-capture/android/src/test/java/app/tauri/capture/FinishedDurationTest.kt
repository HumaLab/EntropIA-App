package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T12 S5a listing duration: the sidecar duration wins when measured
 * (>0); otherwise the fresh ADTS frame scan of the file wins. 0 means
 * still unknown: the UI must not adopt (never fabricate 1 ms).
 */
class FinishedDurationTest {

  @Test
  fun `measured sidecar duration wins over the scan`() {
    assertEquals(56_235L, AdtsRecovery.resolveFinishedDurationMs(56_235L, 10L))
  }

  @Test
  fun `missing sidecar duration falls back to the scan`() {
    assertEquals(213L, AdtsRecovery.resolveFinishedDurationMs(null, 213L))
    assertEquals(213L, AdtsRecovery.resolveFinishedDurationMs(0L, 213L))
    assertEquals(213L, AdtsRecovery.resolveFinishedDurationMs(-5L, 213L))
  }

  @Test
  fun `unknown scan stays unknown, never 1 ms`() {
    assertEquals(0L, AdtsRecovery.resolveFinishedDurationMs(null, 0L))
    assertEquals(0L, AdtsRecovery.resolveFinishedDurationMs(0L, 0L))
    assertEquals(0L, AdtsRecovery.resolveFinishedDurationMs(null, -1L))
  }
}
