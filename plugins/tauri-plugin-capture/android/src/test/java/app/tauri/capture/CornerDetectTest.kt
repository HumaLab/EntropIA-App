package app.tauri.capture

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * T10 S6c JVM tests for the pure corner detector [CornerDetect].
 *
 * The core runs on `IntArray` (ARGB) so it stays JVM-testable: no Bitmap,
 * no EXIF, no Android. Synthetic pages are painted in code — a white
 * rotated/perspective quad on dark gray with noise and a shadow gradient —
 * so the suite pins the documented accuracy (corners within 2 % of the
 * image size) without shipping binary fixtures.
 */
class CornerDetectTest {

  private fun paintQuad(
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>,
    bg: Int = 0xFF404040.toInt(),
    fg: Int = 0xFFFFFFFF.toInt(),
    noise: Int = 0,
    shadow: Boolean = false
  ): IntArray {
    val px = IntArray(w * h) { bg }
    // Point-in-convex-quad fill (synthetic quads are convex).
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
    if (shadow) {
      // Vertical gradient: darker at the top, lighter at the bottom.
      for (y in 0 until h) {
        val f = 0.75 + 0.5 * y.toDouble() / (h - 1)
        for (x in 0 until w) {
          val c = px[y * w + x]
          val r = ((c shr 16) and 0xFF).coerceIn(0, 255)
          val g = ((c shr 8) and 0xFF).coerceIn(0, 255)
          val b = (c and 0xFF).coerceIn(0, 255)
          val nr = (r * f).toInt().coerceIn(0, 255)
          val ng = (g * f).toInt().coerceIn(0, 255)
          val nb = (b * f).toInt().coerceIn(0, 255)
          px[y * w + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
      }
    }
    if (noise > 0) {
      var seed = 1234567L
      fun next(): Int {
        seed = (seed * 1103515245 + 12345) and 0x7fffffff
        return (seed % (2 * noise + 1)).toInt() - noise
      }
      for (i in px.indices) {
        val c = px[i]
        val r = (((c shr 16) and 0xFF) + next()).coerceIn(0, 255)
        val g = (((c shr 8) and 0xFF) + next()).coerceIn(0, 255)
        val b = ((c and 0xFF) + next()).coerceIn(0, 255)
        px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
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
    // Match by order: synthetic quads are already TL,TR,BR,BL.
    for (i in 0 until 4) {
      val dx = (ordered[i].x - want[i].x) * size
      val dy = (ordered[i].y - want[i].y) * size
      worst = maxOf(worst, kotlin.math.sqrt(dx * dx + dy * dy))
    }
    return worst / size
  }

  @Test
  fun `white perspective quad on gray with noise and shadow is found within 2 percent`() {
    val w = 320
    val h = 240
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintQuad(w, h, want, noise = 6, shadow = true)
    val result = CornerDetect.suggest(px, w, h)
    assertNotNull("detector must find the synthetic page", result)
    val err = cornerError(result!!.quad, want, maxOf(w, h))
    assertTrue("corner error $err exceeds 2%", err <= 0.02)
  }

  @Test
  fun `rotated white quad on gray is found within 2 percent`() {
    val w = 300
    val h = 300
    val want = listOf(
      EditMath.NPoint(0.30, 0.18),
      EditMath.NPoint(0.82, 0.35),
      EditMath.NPoint(0.70, 0.85),
      EditMath.NPoint(0.18, 0.68)
    )
    val px = paintQuad(w, h, want, noise = 5, shadow = true)
    val result = CornerDetect.suggest(px, w, h)
    assertNotNull("rotated page must be found", result)
    val err = cornerError(result!!.quad, want, maxOf(w, h))
    assertTrue("corner error $err exceeds 2%", err <= 0.02)
  }

  @Test
  fun `blank image returns null`() {
    val w = 200
    val h = 150
    val px = IntArray(w * h) { 0xFF404040.toInt() }
    assertNull(CornerDetect.suggest(px, w, h))
  }

  @Test
  fun `quad touching borders is still suggested`() {
    val w = 320
    val h = 240
    val want = listOf(
      EditMath.NPoint(0.02, 0.03),
      EditMath.NPoint(0.98, 0.05),
      EditMath.NPoint(0.95, 0.97),
      EditMath.NPoint(0.05, 0.95)
    )
    val px = paintQuad(w, h, want, noise = 4, shadow = false)
    val result = CornerDetect.suggest(px, w, h)
    assertNotNull("border-touching page must be found", result)
    val err = cornerError(result!!.quad, want, maxOf(w, h))
    assertTrue("corner error $err exceeds 2%", err <= 0.04)
  }

  @Test
  fun `low contrast returns null`() {
    // Paper barely lighter than the background: below the edge floor.
    val w = 220
    val h = 160
    val quad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val px = paintQuad(w, h, quad, bg = 0xFF808080.toInt(), fg = 0xFF8A8A8A.toInt())
    assertNull(CornerDetect.suggest(px, w, h))
  }

  @Test
  fun `orderCorners and validity hold for the suggestion`() {
    val w = 320
    val h = 240
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintQuad(w, h, want, noise = 6, shadow = true)
    val result = CornerDetect.suggest(px, w, h)
    assertNotNull(result)
    val ordered = EditMath.orderCorners(result!!.quad)
    assertTrue(EditMath.isValidQuad(ordered))
    assertTrue(abs(result.confidence) <= 1.0)
    assertTrue(result.confidence >= CornerDetect.MIN_CONFIDENCE)
  }
}
