package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T36 S8: every UVDoc flatten run logs one timing line under
 * `EntropiaDewarp` with total ms and inference ms
 * (`ms=<total> infer=<ms> w=<w> h=<h>`), grid and legacy weights
 * alike. The format lives in one pure helper so both `flattenDerived`
 * branches share it.
 */
class DewarpLogLineTest {

  @Test
  fun `grid flatten line carries total and inference ms`() {
    assertEquals(
      "ms=1350 infer=611 w=2000 h=2800",
      CapturePlugin.dewarpLogLine(totalMs = 1350, inferMs = 611, w = 2000, h = 2800)
    )
  }

  @Test
  fun `legacy flatten line carries total and inference ms`() {
    assertEquals(
      "ms=900 infer=700 w=1600 h=1200",
      CapturePlugin.dewarpLogLine(totalMs = 900, inferMs = 700, w = 1600, h = 1200)
    )
  }
}
