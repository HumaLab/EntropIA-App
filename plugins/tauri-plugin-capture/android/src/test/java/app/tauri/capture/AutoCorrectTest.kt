package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tan

/**
 * S9 JVM tests for the automatic capture correction [AutoCorrect].
 *
 * Pure Kotlin on synthetic `IntArray` images (no Bitmap/EXIF/Android):
 * - S9a: the CornerDetect quad is accepted only with a HIGH threshold
 *   (confidence >= 0.6, area 20-90 %, convex, sane angles, not a
 *   near-identity full frame); low contrast, blank and busy backgrounds
 *   yield no quad.
 * - S9b: the projection-profile deskew recovers a known 3.5° tilt of
 *   text-like stripes within 0.5°, returns 0 for a straight page and for
 *   noise, and only fires on a sharp peak.
 * - S9c: the margin trim removes a dark border band, never trims more
 *   than 8 % per side, and refuses a light border.
 */
class AutoCorrectTest {

  private fun paintPage(
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>,
    bg: Int = 0xFF202020.toInt(),
    fg: Int = 0xFFFFFFFF.toInt()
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

  /** Text-like horizontal stripes sheared by `tiltDeg` (right side lower). */
  private fun paintStripes(
    w: Int,
    h: Int,
    tiltDeg: Double,
    period: Int = 24,
    thick: Int = 8
  ): IntArray {
    val t = tan(Math.toRadians(tiltDeg))
    val px = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        val v = (((y - x * t) % period) + period) % period
        px[y * w + x] = if (v < thick) 0xFF101010.toInt() else 0xFFFFFFFF.toInt()
      }
    }
    return px
  }

  private fun paintNoise(w: Int, h: Int, seed: Long = 987654321L): IntArray {
    var s = seed
    fun next(bound: Int): Int {
      s = (s * 1103515245 + 12345) and 0x7fffffff
      return (s % bound).toInt()
    }
    return IntArray(w * h) {
      val v = next(256)
      (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
  }

  private fun luma(px: IntArray, x: Int, y: Int, w: Int): Int {
    val c = px[y * w + x]
    return (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
  }

  // ---- S9a: high-threshold quad gate ---------------------------------

  @Test
  fun `clean perspective page is accepted above the high threshold`() {
    val w = 480
    val h = 360
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintPage(w, h, want)
    val result = AutoCorrect.correct(px, w, h)
    assertNotNull("clean page must yield a quad", result.quad)
    assertTrue(
      "confidence ${result.confidence} must clear ${AutoCorrect.QUAD_MIN_CONFIDENCE}",
      result.confidence >= AutoCorrect.QUAD_MIN_CONFIDENCE
    )
    val ordered = EditMath.orderCorners(result.quad!!)
    var worst = 0.0
    for (i in 0 until 4) {
      val dx = (ordered[i].x - want[i].x) * maxOf(w, h)
      val dy = (ordered[i].y - want[i].y) * maxOf(w, h)
      worst = maxOf(worst, kotlin.math.sqrt(dx * dx + dy * dy))
    }
    assertTrue("corner error ${worst / maxOf(w, h)} exceeds 3%", worst / maxOf(w, h) <= 0.03)
  }

  @Test
  fun `correct with a refine decode keeps the accepted quad`() {
    // R9c: detection runs on the small decode, refinement/warp on the
    // larger one; the decision must not move.
    val w = 480
    val h = 360
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintPage(w, h, want)
    val rw = w * 2
    val rh = h * 2
    val ref = IntArray(rw * rh) { i -> px[(i / rw / 2) * w + (i % rw / 2)] }
    val a = AutoCorrect.correct(px, w, h)
    val b = AutoCorrect.correct(px, w, h, null, ref, rw, rh)
    assertNotNull(a.quad)
    assertNotNull(b.quad)
    var worst = 0.0
    for (i in 0 until 4) {
      val dx = (a.quad!![i].x - b.quad!![i].x) * maxOf(w, h)
      val dy = (a.quad!![i].y - b.quad!![i].y) * maxOf(w, h)
      worst = maxOf(worst, kotlin.math.sqrt(dx * dx + dy * dy))
    }
    assertTrue("refine decode moved the quad by ${worst / maxOf(w, h)}", worst / maxOf(w, h) <= 0.02)
  }

  @Test
  fun `blank page yields no quad and no deskew`() {    val w = 320
    val h = 240
    val px = IntArray(w * h) { 0xFF808080.toInt() }
    val result = AutoCorrect.correct(px, w, h)
    assertNull(result.quad)
    assertEquals(0.0, result.straightenDegrees, 0.0)
    assertEquals(0.0, result.confidence, 0.0)
  }

  @Test
  fun `low contrast page is rejected`() {
    // Barely visible page (luma step 8): below the edge-strength floor,
    // so no quad clears even the low suggestion gate.
    val w = 320
    val h = 240
    val quad = EditMath.rectToQuad(0.15, 0.1, 0.7, 0.8)
    val px = paintPage(w, h, quad, bg = 0xFF787878.toInt(), fg = 0xFF808080.toInt())
    val result = AutoCorrect.correct(px, w, h)
    assertNull("low-contrast page must not auto-correct", result.quad)
  }

  @Test
  fun `busy background with no dominant page yields no quad`() {
    // A desk full of small scraps: many weak edges, no page-like quad
    // with 60 % edge support.
    val w = 320
    val h = 240
    val px = IntArray(w * h) { 0xFF6E6E6E.toInt() }
    var seed = 424242L
    fun next(bound: Int): Int {
      seed = (seed * 1103515245 + 12345) and 0x7fffffff
      return (seed % bound).toInt()
    }
    repeat(40) {
      val rw = 8 + next(30)
      val rh = 8 + next(24)
      val rx = next(w - rw)
      val ry = next(h - rh)
      val v = 150 + next(80)
      val c = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
      for (y in ry until ry + rh) {
        for (x in rx until rx + rw) {
          px[y * w + x] = c
        }
      }
    }
    val result = AutoCorrect.correct(px, w, h)
    assertNull("busy background must not auto-correct", result.quad)
  }

  @Test
  fun `acceptQuad enforces the high gate on fabricated suggestions`() {
    val good = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val full = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val tiny = EditMath.rectToQuad(0.4, 0.4, 0.1, 0.1)
    // Below the high threshold: the suggestion floor (0.30) is not enough.
    assertFalse(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(good, 0.45)))
    // Near-identity full frame: nothing to correct.
    assertFalse(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(full, 0.95)))
    // Tiny quad: not a page.
    assertFalse(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(tiny, 0.95)))
    // Strong page-like quad: accepted.
    assertTrue(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(good, 0.80)))
  }

  // ---- S9b: projection-profile deskew --------------------------------

  @Test
  fun `deskew recovers a known 3 point 5 degree tilt within half a degree`() {
    val px = paintStripes(400, 300, 3.5)
    val skew = AutoCorrect.estimateSkew(px, 400, 300)
    // The estimator returns the correction to apply: the opposite sign.
    assertEquals(-3.5, skew, 0.5)
  }

  @Test
  fun `deskew returns zero for a straight page`() {
    val px = paintStripes(400, 300, 0.0)
    assertEquals(0.0, AutoCorrect.estimateSkew(px, 400, 300), 0.0)
  }

  @Test
  fun `deskew returns zero for noise`() {
    val px = paintNoise(200, 150)
    assertEquals(0.0, AutoCorrect.estimateSkew(px, 200, 150), 0.0)
  }

  @Test
  fun `deskew ignores a sub-step tilt`() {
    // A 0.2° tilt is below one sweep step: correcting it is noise.
    val px = paintStripes(400, 300, 0.2)
    assertEquals(0.0, AutoCorrect.estimateSkew(px, 400, 300), 0.0)
  }

  // ---- S9c: margin trim ------------------------------------------------

  @Test
  fun `trim removes a dark border band`() {
    val w = 400
    val h = 300
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (y in 0 until h) {
      for (x in 0 until (w * 0.05).toInt()) {
        px[y * w + x] = 0xFF282828.toInt()
      }
    }
    val trim = AutoCorrect.estimateTrim(px, w, h)
    assertEquals(0.05, trim.left, 0.015)
    assertEquals(0.0, trim.top, 1e-9)
    assertEquals(0.0, trim.right, 1e-9)
    assertEquals(0.0, trim.bottom, 1e-9)
  }

  @Test
  fun `trim never exceeds 8 percent per side`() {
    val w = 400
    val h = 300
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (y in 0 until h) {
      for (x in 0 until (w * 0.15).toInt()) {
        px[y * w + x] = 0xFF282828.toInt()
      }
    }
    val trim = AutoCorrect.estimateTrim(px, w, h)
    assertTrue("trim ${trim.left} exceeds 8%", trim.left <= AutoCorrect.TRIM_MAX_FRACTION + 1e-9)
    assertTrue("wide band must still trim the capped 8%", trim.left >= 0.07)
  }

  @Test
  fun `trim refuses a light border`() {
    // A light-gray edge (luma gap 20 < 25) is paper tone, not table.
    val w = 400
    val h = 300
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (y in 0 until h) {
      for (x in 0 until (w * 0.05).toInt()) {
        px[y * w + x] = 0xFFEBEBEB.toInt()
      }
    }
    val trim = AutoCorrect.estimateTrim(px, w, h)
    assertEquals(0.0, trim.left, 1e-9)
    assertEquals(0.0, trim.top, 1e-9)
    assertEquals(0.0, trim.right, 1e-9)
    assertEquals(0.0, trim.bottom, 1e-9)
  }

  @Test
  fun `trim on a mostly dark image bails out`() {
    val w = 200
    val h = 150
    val px = IntArray(w * h) { 0xFF303030.toInt() }
    val trim = AutoCorrect.estimateTrim(px, w, h)
    assertEquals(0.0, trim.left, 1e-9)
    assertEquals(0.0, trim.top, 1e-9)
    assertEquals(0.0, trim.right, 1e-9)
    assertEquals(0.0, trim.bottom, 1e-9)
  }

  // ---- S9c fold + warp plumbing ---------------------------------------

  @Test
  fun `warpQuad maps a full frame to itself`() {
    val w = 120
    val h = 90
    val px = paintNoise(w, h)
    val full = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val warped = AutoCorrect.warpQuad(px, w, h, full)
    assertNotNull(warped)
    assertEquals(w, warped!!.width)
    assertEquals(h, warped.height)
    var diff = 0
    for (i in px.indices) if (px[i] != warped.pixels[i]) diff++
    assertTrue("identity warp differs in $diff px", diff.toDouble() / px.size <= 0.01)
  }

  // ---- R9c S9a: focal-aware warp size ---------------------------------
  // Same steep-tilt loose fixture as EditMathTest (S22 f35 = 24 mm,
  // downscaled 4x to 765x1020, fPx = 680): without focal the size falls
  // back to the landscape side-length mean (the field bug), with focal
  // it recovers a portrait A4-snapped rectangle.

  private val steepLooseQuad = listOf(
    EditMath.NPoint(0.3894340030603214, 0.4269410881652562),
    EditMath.NPoint(0.5833676885092378, 0.4267122299199624),
    EditMath.NPoint(0.5912894181462264, 0.5608056092281803),
    EditMath.NPoint(0.4309021496034363, 0.5612572246566437)
  )

  @Test
  fun `paperConsistent vetoes a refinement that changes the snapped paper`() {
    // Field o3 (1200x1600 work, fPx = 1066.7): the coarse quad snaps to
    // √2 while the clutter-locked refinement (keyboard row) snaps to
    // Carta — the refinement must lose.
    val coarse = listOf(
      EditMath.NPoint(0.0392, 0.2301),
      EditMath.NPoint(0.9232, 0.2368),
      EditMath.NPoint(0.9598, 0.6752),
      EditMath.NPoint(0.0691, 0.7299)
    )
    val clutter = listOf(
      EditMath.NPoint(0.0266, 0.2294),
      EditMath.NPoint(0.9342, 0.2354),
      EditMath.NPoint(0.8585, 0.6818),
      EditMath.NPoint(0.1150, 0.7274)
    )
    assertFalse(AutoCorrect.paperConsistent(coarse, clutter, 1200, 1600, 1066.67))
  }

  @Test
  fun `paperConsistent keeps a refinement on the same paper`() {
    // Field o2: coarse and refined both snap to √2.
    val coarse = listOf(
      EditMath.NPoint(0.0564, 0.2567),
      EditMath.NPoint(0.9395, 0.2551),
      EditMath.NPoint(0.9687, 0.7042),
      EditMath.NPoint(0.0647, 0.7340)
    )
    val refined = listOf(
      EditMath.NPoint(0.0491, 0.2435),
      EditMath.NPoint(0.9369, 0.2563),
      EditMath.NPoint(0.9661, 0.7066),
      EditMath.NPoint(0.1278, 0.7363)
    )
    assertTrue(AutoCorrect.paperConsistent(coarse, refined, 1200, 1600, 1066.67))
  }

  @Test
  fun `paperConsistent passes without a focal length or an opinion`() {
    val coarse = listOf(
      EditMath.NPoint(0.0392, 0.2301),
      EditMath.NPoint(0.9232, 0.2368),
      EditMath.NPoint(0.9598, 0.6752),
      EditMath.NPoint(0.0691, 0.7299)
    )
    val clutter = listOf(
      EditMath.NPoint(0.0266, 0.2294),
      EditMath.NPoint(0.9342, 0.2354),
      EditMath.NPoint(0.8585, 0.6818),
      EditMath.NPoint(0.1150, 0.7274)
    )
    // No focal: no paper opinion, never vetoes.
    assertTrue(AutoCorrect.paperConsistent(coarse, clutter, 1200, 1600, null))
    // Identical quads trivially agree.
    assertTrue(AutoCorrect.paperConsistent(coarse, coarse, 1200, 1600, 1066.67))
  }

  @Test
  fun `warpQuad without focal falls back to landscape on the steep loose quad`() {
    val w = 765
    val h = 1020
    val px = paintPage(w, h, steepLooseQuad)
    val warped = AutoCorrect.warpQuad(px, w, h, steepLooseQuad)
    assertNotNull(warped)
    assertTrue(
      "expected landscape fallback, got ${warped!!.width}x${warped.height}",
      warped.width > warped.height
    )
  }

  @Test
  fun `warpQuad with focal recovers portrait A4 on the steep loose quad`() {
    val w = 765
    val h = 1020
    val px = paintPage(w, h, steepLooseQuad)
    val warped = AutoCorrect.warpQuad(px, w, h, steepLooseQuad, 680.0)
    assertNotNull(warped)
    assertTrue(
      "expected portrait, got ${warped!!.width}x${warped.height}",
      warped.height > warped.width
    )
    assertEquals(
      1.0 / kotlin.math.sqrt(2.0),
      warped.width.toDouble() / warped.height,
      0.02
    )
  }

  @Test
  fun `luma helper sanity`() {
    val px = intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt())
    assertEquals(255, luma(px, 0, 0, 2))
    assertEquals(0, luma(px, 1, 0, 2))
    assertTrue(abs(0) == 0)
  }

  // ---- R9 field diagnostics: one-line decision summary ----------------

  @Test
  fun `describe reports an empty result as no correction`() {
    val summary = AutoCorrect.describe(AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0))
    assertTrue("empty result must read as none, got: $summary", summary.contains("none"))
    assertTrue(summary.contains("confidence=0.0"))
  }

  @Test
  fun `describe reports a quad result as apply with its gates`() {
    val quad = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val summary = AutoCorrect.describe(
      AutoCorrect.Result(quad, -3.5, AutoCorrect.CropFractions.ZERO, 0.87)
    )
    assertTrue("quad result must read as apply, got: $summary", summary.contains("apply"))
    assertTrue(summary.contains("confidence=0.87"))
    assertTrue(summary.contains("skew=-3.5"))
  }

  @Test
  fun `describe reports a trim-only result as apply with its bands`() {
    val trim = AutoCorrect.CropFractions(left = 0.02, top = 0.0, right = 0.0, bottom = 0.04)
    val summary = AutoCorrect.describe(AutoCorrect.Result(null, 0.0, trim, 0.0))
    assertTrue("trim result must read as apply, got: $summary", summary.contains("apply"))
    assertTrue(summary.contains("left=0.02"))
    assertTrue(summary.contains("bottom=0.04"))
  }

  // ---- R9d: rotation + skin trim plumbing --------------------------

  @Test
  fun `rotateWarped maps quarter turns exactly`() {
    // 2x1 image: [a b]; 90 CW -> 1x2 [b / a]? Verify index remap.
    val px = intArrayOf(0xFF0000FF.toInt(), 0xFF00FF00.toInt())
    val r90 = AutoCorrect.rotateWarped(px, 2, 1, 90)
    assertNotNull(r90)
    assertEquals(1, r90!!.width)
    assertEquals(2, r90.height)
    assertEquals(px[0], r90.pixels[0])
    assertEquals(px[1], r90.pixels[1])
    val r270 = AutoCorrect.rotateWarped(px, 2, 1, 270)
    assertNotNull(r270)
    assertEquals(1, r270!!.width)
    assertEquals(2, r270.height)
    assertEquals(px[1], r270.pixels[0])
    assertEquals(px[0], r270.pixels[1])
    val r180 = AutoCorrect.rotateWarped(px, 2, 1, 180)
    assertNotNull(r180)
    assertEquals(2, r180!!.width)
    assertEquals(1, r180.height)
    assertEquals(px[1], r180.pixels[0])
    assertEquals(px[0], r180.pixels[1])
  }

  @Test
  fun `correct on a clean page returns no rotation`() {
    // White quad, no text: orientation has no ink to read.
    val w = 480
    val h = 360
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintPage(w, h, want)
    val result = AutoCorrect.correct(px, w, h)
    assertNotNull(result.quad)
    assertEquals(0, result.rotationDegrees)
    assertTrue(result.skinTrim.isZero())
  }

  @Test
  fun `describe reports rotation and skin trim`() {
    val quad = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val skin = AutoCorrect.CropFractions(left = 0.05, top = 0.0, right = 0.0, bottom = 0.0)
    val applied = AutoCorrect.CropFractions(left = 0.05, top = 0.0, right = 0.0, bottom = 0.0)
    val summary = AutoCorrect.describe(
      AutoCorrect.Result(quad, 0.0, AutoCorrect.CropFractions.ZERO, 0.87, 270, 0.58, "sideways-ccw", skin, applied)
    )
    assertTrue("rotation result must read as apply, got: $summary", summary.contains("apply"))
    assertTrue(summary.contains("rotation=270"))
    assertTrue(summary.contains("orientationConfidence=0.58"))
    assertTrue(summary.contains("sideways-ccw"))
    assertTrue(summary.contains("skinTrim=left=0.05"))
  }
}
