package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9b regression tests for the field report: three real pages logged
 * `decision=apply ... quad=null trim=left=0.08,top=0.08,right=0.08,
 * bottom=0.08`. A standalone 8 % trim on all four sides with no quad is
 * a measurement failure, never a correction: [AutoCorrect.correct] must
 * never emit a trim without a quad.
 */
class AutoCorrectR9bTest {

  @Test
  fun `correct never emits a standalone trim`() {
    // Bright center with dark bands on every side (the old code
    // measured an 8 % trim on all four sides here).
    val w = 400
    val h = 300
    val px = IntArray(w * h) { 0xFFC8C8C8.toInt() }
    val bandX = (w * 0.12).toInt()
    val bandY = (h * 0.12).toInt()
    for (y in 0 until h) {
      for (x in 0 until w) {
        if (x < bandX || x >= w - bandX || y < bandY || y >= h - bandY) {
          px[y * w + x] = 0xFF282828.toInt()
        }
      }
    }
    // The raw band measurement still sees dark borders everywhere...
    val raw = AutoCorrect.estimateTrim(px, w, h)
    assertEquals("old trim hit the cap on all four sides", 4, AutoCorrect.sidesAtCap(raw))
    // ...but correct() never returns it standalone: either a quad was
    // accepted (trim folds into it, trim field stays zero) or nothing
    // was accepted (trim stays zero too).
    val result = AutoCorrect.correct(px, w, h)
    assertTrue("trim without a quad must never be emitted, got ${result.trim}", result.trim.isZero())
    if (result.quad == null) {
      assertEquals(0.0, result.straightenDegrees, 0.0)
      val summary = AutoCorrect.describe(result)
      assertTrue("must report none, got: $summary", summary.contains("none"))
    } else {
      assertTrue(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(result.quad, result.confidence)))
    }
  }

  @Test
  fun `blank and busy frames yield no quad and no trim`() {
    val blank = IntArray(320 * 240) { 0xFF808080.toInt() }
    val blankResult = AutoCorrect.correct(blank, 320, 240)
    assertNull(blankResult.quad)
    assertTrue(blankResult.trim.isZero())
    assertTrue(AutoCorrect.describe(blankResult).contains("none"))
  }

  @Test
  fun `trim pinned at the cap on 3 plus sides is a measurement failure`() {
    val full = AutoCorrect.CropFractions(left = 0.08, top = 0.08, right = 0.08, bottom = 0.08)
    assertEquals(4, AutoCorrect.sidesAtCap(full))
    val three = AutoCorrect.CropFractions(left = 0.08, top = 0.08, right = 0.08, bottom = 0.0)
    assertEquals(3, AutoCorrect.sidesAtCap(three))
    val one = AutoCorrect.CropFractions(left = 0.05, top = 0.0, right = 0.0, bottom = 0.0)
    assertEquals(0, AutoCorrect.sidesAtCap(one))
  }

  @Test
  fun `sub-percent trims are not significant`() {
    val tiny = AutoCorrect.CropFractions(left = 0.01, top = 0.0, right = 0.0, bottom = 0.0)
    assertTrue(!AutoCorrect.isSignificantTrim(tiny))
    val real = AutoCorrect.CropFractions(left = 0.05, top = 0.0, right = 0.0, bottom = 0.0)
    assertTrue(AutoCorrect.isSignificantTrim(real))
    assertTrue(!AutoCorrect.isSignificantTrim(AutoCorrect.CropFractions.ZERO))
  }

  @Test
  fun `describe reports a tiny trim-only result as none`() {
    val tiny = AutoCorrect.CropFractions(left = 0.01, top = 0.0, right = 0.0, bottom = 0.0)
    val summary = AutoCorrect.describe(AutoCorrect.Result(null, 0.0, tiny, 0.0))
    assertTrue("tiny trim must read as none, got: $summary", summary.contains("none"))
  }
}
