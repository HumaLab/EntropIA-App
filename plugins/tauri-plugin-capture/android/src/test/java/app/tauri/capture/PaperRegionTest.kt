package app.tauri.capture

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9b JVM tests for the photometric paper-region detector [PaperRegion].
 *
 * The field report: [CornerDetect] (Hough line pairs) finds nothing on
 * real desk photos (confidence 0.0, quad null) while the margin trim
 * still fires at the 8 % cap on all four sides. [PaperRegion] must find
 * the sheet by its brightness instead, survive a hand covering a margin,
 * and stay silent on blank frames.
 */
class PaperRegionTest {

  private fun paintPoly(
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>,
    bg: Int = 0xFF2A2A35.toInt(),
    fg: Int = 0xFFF5F2EA.toInt()
  ): IntArray {
    val px = IntArray(w * h) { bg }
    fun inside(x: Int, y: Int): Boolean {
      val nx = x.toDouble() / (w - 1)
      val ny = y.toDouble() / (h - 1)
      var sign = 0
      for (i in 0 until 4) {
        val a = quad[i]
        val b = quad[(i + 1) % 4]
        val cross = (b.x - a.x) * (ny - a.y) - (b.y - a.y) * (nx - a.x)
        val s = when {
          cross > 1e-9 -> 1
          cross < -1e-9 -> -1
          else -> 0
        }
        if (s != 0) {
          if (sign == 0) sign = s
          else if (sign != s) return false
        }
      }
      return true
    }
    for (y in 0 until h) {
      for (x in 0 until w) {
        if (inside(x, y)) px[y * w + x] = fg
      }
    }
    return px
  }

  private fun clutterBackground(w: Int, h: Int, seed: Long = 777L): IntArray {
    var s = seed
    fun next(bound: Int): Int {
      s = (s * 1103515245 + 12345) and 0x7fffffff
      return (s % bound).toInt()
    }
    val px = IntArray(w * h)
    for (i in px.indices) {
      // Dark cluttered desk: low luma, mixed chroma.
      val r = 20 + next(50)
      val g = 20 + next(45)
      val b = 25 + next(55)
      px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    // Bright non-paper scraps (small: never 15 % alone).
    repeat(25) {
      val rw = 6 + next(28)
      val rh = 6 + next(22)
      val rx = next(w - rw)
      val ry = next(h - rh)
      val v = 150 + next(60)
      val c = (0xFF shl 24) or (v shl 16) or (v shl 8) or (v - 20)
      for (y in ry until ry + rh) {
        for (x in rx until rx + rw) {
          px[y * w + x] = c
        }
      }
    }
    return px
  }

  private fun cornerError(
    got: List<EditMath.NPoint>,
    want: List<EditMath.NPoint>,
    size: Int
  ): Double {
    val ordered = EditMath.orderCorners(got)
    var worst = 0.0
    for (i in 0 until 4) {
      val dx = (ordered[i].x - want[i].x) * size
      val dy = (ordered[i].y - want[i].y) * size
      worst = maxOf(worst, kotlin.math.sqrt(dx * dx + dy * dy))
    }
    return worst / size
  }

  @Test
  fun `white rotated quad on dark clutter with a skin blob on one edge is found within 3 percent`() {
    val w = 480
    val h = 640
    val want = listOf(
      EditMath.NPoint(0.18, 0.22),
      EditMath.NPoint(0.84, 0.14),
      EditMath.NPoint(0.90, 0.86),
      EditMath.NPoint(0.12, 0.78)
    )
    val px = clutterBackground(w, h)
    // Paint the sheet over the clutter.
    val sheet = paintPoly(w, h, want)
    for (i in px.indices) {
      val c = sheet[i]
      val r = (c shr 16) and 0xFF
      // Sheet fill is near-white; copy it over.
      if (r > 200) px[i] = c
    }
    // Skin-toned blob covering part of the left edge (hand): mid luma,
    // clearly chromatic, must not join the paper component.
    val skin = (0xFF shl 24) or (198 shl 16) or (148 shl 8) or 118
    val cx = (0.14 * (w - 1)).toInt()
    val cy = (0.50 * (h - 1)).toInt()
    val rad = 34
    for (y in (cy - rad)..(cy + rad)) {
      for (x in (cx - rad)..(cx + rad)) {
        if (x < 0 || x >= w || y < 0 || y >= h) continue
        val dx = x - cx
        val dy = y - cy
        if (dx * dx + dy * dy <= rad * rad) px[y * w + x] = skin
      }
    }
    val result = PaperRegion.detect(px, w, h)
    assertNotNull("paper with a hand on its edge must still be found", result)
    val err = cornerError(result!!.quad, EditMath.orderCorners(want), maxOf(w, h))
    assertTrue("corner error $err exceeds 3%", err <= 0.03)
    assertTrue(
      "confidence ${result.confidence} must clear the auto gate",
      result.confidence >= AutoCorrect.QUAD_MIN_CONFIDENCE
    )
  }

  @Test
  fun `blank frame yields none`() {
    val w = 320
    val h = 240
    val px = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull(PaperRegion.detect(px, w, h))
  }

  @Test
  fun `low contrast sheet is rejected`() {
    val w = 320
    val h = 240
    val quad = EditMath.rectToQuad(0.15, 0.1, 0.7, 0.8)
    val px = paintPoly(w, h, quad, bg = 0xFF787878.toInt(), fg = 0xFF808080.toInt())
    assertNull("luma gap 8 < 25 must not read as paper", PaperRegion.detect(px, w, h))
  }

  @Test
  fun `busy background without a dominant sheet yields none`() {
    val w = 320
    val h = 240
    val px = clutterBackground(w, h)
    assertNull(PaperRegion.detect(px, w, h))
  }

  @Test
  fun `autoCorrect prefers paper over hough on the cluttered sheet with a hand`() {
    val w = 480
    val h = 640
    val want = listOf(
      EditMath.NPoint(0.18, 0.22),
      EditMath.NPoint(0.84, 0.14),
      EditMath.NPoint(0.90, 0.86),
      EditMath.NPoint(0.12, 0.78)
    )
    val px = clutterBackground(w, h)
    val sheet = paintPoly(w, h, want)
    for (i in px.indices) {
      val r = (sheet[i] shr 16) and 0xFF
      if (r > 200) px[i] = sheet[i]
    }
    val skin = (0xFF shl 24) or (198 shl 16) or (148 shl 8) or 118
    val cx = (0.14 * (w - 1)).toInt()
    val cy = (0.50 * (h - 1)).toInt()
    val rad = 34
    for (y in (cy - rad)..(cy + rad)) {
      for (x in (cx - rad)..(cx + rad)) {
        if (x < 0 || x >= w || y < 0 || y >= h) continue
        val dx = x - cx
        val dy = y - cy
        if (dx * dx + dy * dy <= rad * rad) px[y * w + x] = skin
      }
    }
    val result = AutoCorrect.correct(px, w, h)
    assertNotNull("auto-correct must accept the paper quad", result.quad)
    // R9d: the warped page carries the skin blob on its left edge, so
    // the skin trim folds into the quad (left inset up to 6 %): the
    // clean right side must still land within 3 %, the left side may
    // sit inward by the folded skin trim, never outward.
    val ordered = EditMath.orderCorners(result.quad!!)
    val ref = EditMath.orderCorners(want)
    val size = maxOf(w, h).toDouble()
    for (i in listOf(1, 2)) {
      val dx = (ordered[i].x - ref[i].x) * size
      val dy = (ordered[i].y - ref[i].y) * size
      val e = kotlin.math.sqrt(dx * dx + dy * dy) / size
      assertTrue("clean corner $i error $e exceeds 3%", e <= 0.03)
    }
    assertTrue(
      "skin trim must fire on the thumb side, got ${result.skinTrim}",
      result.skinTrim.left > 0.0
    )
    assertTrue(
      "skin trim caps at 6 %, got ${result.skinTrim.left}",
      result.skinTrim.left <= 0.06 + 1e-9
    )
    for (i in listOf(0, 3)) {
      // Left corners: inward only (x grows), by at most the skin cap.
      val inset = ordered[i].x - ref[i].x
      assertTrue("left corner $i must not move outward, inset=$inset", inset >= -0.01)
      assertTrue("left corner $i inset $inset exceeds 6 %", inset <= 0.06 + 0.01)
    }
  }
}
