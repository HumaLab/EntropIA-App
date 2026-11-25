package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9d skin-trim tests (RED): on the warped page, skin-tone pixels
 * touching a border trim that side inward until the band is clear
 * (max 6 % per side, only that side). Reuses [EdgeRefine.isSkinPixel].
 */
class SkinTrimTest {

  private val skinColor = (0xFF shl 24) or (184 shl 16) or (128 shl 8) or 105

  private fun paintPaper(w: Int, h: Int): IntArray =
    IntArray(w * h) { 0xFFFFFFFF.toInt() }

  private fun paintThumbLeft(px: IntArray, w: Int, h: Int, widthFrac: Double = 0.05) {
    // Thumb blob touching the left edge, middle band (like the field).
    val cx = 0.0
    val cy = h / 2.0
    val rx = w * widthFrac
    val ry = h * 0.18
    for (y in 0 until h) for (x in 0 until w) {
      val dx = (x - cx) / rx
      val dy = (y - cy) / ry
      if (dx * dx + dy * dy <= 1.0) px[y * w + x] = skinColor
    }
  }

  @Test
  fun `thumb on the left edge trims only the left side`() {
    val w = 600
    val h = 800
    val px = paintPaper(w, h)
    paintThumbLeft(px, w, h, 0.05)
    val trim = SkinTrim.estimate(px, w, h)
    assertTrue("left must trim ~5 %, got ${trim.left}", trim.left >= 0.03 && trim.left <= 0.06)
    assertEquals("top must stay 0, got ${trim.top}", 0.0, trim.top, 1e-9)
    assertEquals("right must stay 0, got ${trim.right}", 0.0, trim.right, 1e-9)
    assertEquals("bottom must stay 0, got ${trim.bottom}", 0.0, trim.bottom, 1e-9)
  }

  @Test
  fun `clean page trims nothing`() {
    val w = 600
    val h = 800
    val px = paintPaper(w, h)
    val trim = SkinTrim.estimate(px, w, h)
    assertTrue("clean page must not trim, got $trim", trim.isZero())
  }

  @Test
  fun `wide thumb caps at six percent`() {
    val w = 600
    val h = 800
    val px = paintPaper(w, h)
    paintThumbLeft(px, w, h, 0.12)
    val trim = SkinTrim.estimate(px, w, h)
    assertTrue("wide thumb must cap at 6 %, got ${trim.left}", trim.left <= 0.06 + 1e-9)
    assertTrue("wide thumb must still trim, got ${trim.left}", trim.left >= 0.05)
  }
}
