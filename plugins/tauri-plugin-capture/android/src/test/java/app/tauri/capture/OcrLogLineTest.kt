package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T40 S6: every OCR run logs one timing line under `EntropiaOcr`
 * (model id, total ms, detection ms, recognition ms, line count and
 * image size; no paths). The format lives in one pure helper like the
 * dewarp line.
 *
 * T50 S6: the line carries the model id that ran (`ocr` | `ocr-fast`),
 * so the S22 log tells manual (full) and automatic (fast) runs apart.
 */
class OcrLogLineTest {

  @Test
  fun `ocr line carries model total det rec lines and size`() {
    assertEquals(
      "model=ocr ms=2100 det=1500 rec=400 lines=12 w=2480 h=3508",
      CapturePlugin.ocrLogLine(modelId = "ocr", totalMs = 2100, detMs = 1500, recMs = 400, lines = 12, w = 2480, h = 3508)
    )
  }

  @Test
  fun `ocr line carries the fast model id`() {
    assertEquals(
      "model=ocr-fast ms=900 det=800 rec=0 lines=0 w=1600 h=1200",
      CapturePlugin.ocrLogLine(modelId = "ocr-fast", totalMs = 900, detMs = 800, recMs = 0, lines = 0, w = 1600, h = 1200)
    )
  }
}
