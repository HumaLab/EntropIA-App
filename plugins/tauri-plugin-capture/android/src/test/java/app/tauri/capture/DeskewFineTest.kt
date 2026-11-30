package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.tan
import kotlin.random.Random

/**
 * T22 S5-S6-S8 RED: fine residual-tilt (deskew) fixtures.
 *
 * The classic projection-profile deskew (AutoCorrect.estimateSkew,
 * ±15° / 0.5° / peak gate 1.25) leaves few-degree tilts behind whenever
 * its peak gate abstains on real pages. These synthetic fixtures pin the
 * new behavior BEFORE it is implemented:
 *
 * - [AutoCorrect.estimateSkewDetailed]: same angles as estimateSkew plus
 *   the peak sharpness ratio and the text mass that decided it.
 * - [AutoCorrect.estimateSkewFine]: narrow-range (±5°), fine-step
 *   (0.25°) second stage with a lower peak gate: fires where coarse
 *   abstains, vetoed by halves/blocks/prominence disagreement
 *   (spread/curve signature) and by partial-page coverage.
 * - [AutoCorrect.estimateSkewWide]: wide-range (±30°) stage for
 *   hand-held rolls, same gate plus prominence and block consensus.
 * - Full-frame straighten: a rotation-only (no-quad) result whose
 *   orientation was actually decided now carries the measured residual
 *   tilt instead of 0 (page-masked when a whole-page quad is known,
 *   eroded inside), with provenance in
 *   [AutoCorrect.Result.straightenMethod].
 */
class DeskewFineTest {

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

  private fun paintNoise(w: Int, h: Int, seed: Long = 31337L): IntArray {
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

  /**
   * Borderless upright text (no quad possible): word fragments with
   * Spanish-frequency ascenders, like PageOrientationTest (proven
   * upright voter). Rotated variants are tilted shots.
   */
  private fun fullFrameUprightText(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val rnd = Random(7L)
    val lines = 12
    val top = (h * 0.10).toInt()
    val bottom = (h * 0.90).toInt()
    val lineH = (bottom - top) / lines
    val xh = maxOf(4, lineH * 3 / 10)
    val ascH = maxOf(2, lineH * 2 / 10)
    val descH = maxOf(2, lineH * 2 / 10)
    for (li in 0 until lines) {
      val yBase = top + li * lineH + lineH / 2
      val yCore0 = yBase - xh / 2
      val yCore1 = yBase + xh / 2
      var x = (w * 0.08).toInt()
      val xEnd = (w * 0.92).toInt()
      while (x < xEnd) {
        val fragW = 20 + rnd.nextInt(40)
        val x1 = minOf(xEnd, x + fragW)
        for (y in yCore0 until yCore1) {
          if (y in 0 until h) for (xx in x until x1) px[y * w + xx] = 0xFF101010.toInt()
        }
        var cx = x + 2
        while (cx < x1) {
          val r = rnd.nextDouble()
          if (r < 0.45) {
            for (y in (yCore0 - ascH) until yCore0) {
              if (y in 0 until h) for (dx in 0..2) {
                val xx = cx + dx
                if (xx in 0 until w) px[y * w + xx] = 0xFF101010.toInt()
              }
            }
          } else if (r < 0.60) {
            for (y in yCore1 until (yCore1 + descH)) {
              if (y in 0 until h) for (dx in 0..2) {
                val xx = cx + dx
                if (xx in 0 until w) px[y * w + xx] = 0xFF101010.toInt()
              }
            }
          }
          cx += 6
        }
        x = x1 + 8 + rnd.nextInt(14)
      }
    }
    return Triple(px, w, h)
  }

  /** Same text rotated clockwise by `tiltDeg` (a tilted shot). */
  private fun fullFrameTiltedText(tiltDeg: Double, w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val (src, _, _) = fullFrameUprightText(w, h)
    // CW rotation in y-down coords; inverse-map with nearest neighbor.
    val r = Math.toRadians(-tiltDeg)
    val c = kotlin.math.cos(r)
    val sn = kotlin.math.sin(r)
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (y in 0 until h) {
      for (x in 0 until w) {
        val dx = x - w / 2.0
        val dy = y - h / 2.0
        val sx = (dx * c - dy * sn + w / 2.0).toInt()
        val sy = (dx * sn + dy * c + h / 2.0).toInt()
        if (sx in 0 until w && sy in 0 until h) px[y * w + x] = src[sy * w + sx]
      }
    }
    return Triple(px, w, h)
  }

  private fun guess(rotationToApply: Int, probability: Float) =
    AutoCorrect.OrientationGuess(
      rotationToApply = rotationToApply,
      probability = probability,
      probs = floatArrayOf(0.1f, 0.1f, 0.1f, 0.7f),
      modelId = "pp-lcnet-doc-ori",
      modelVersion = "7330ab7",
      modelSha256 = "abc"
    )

  // ---- estimateSkewDetailed: parity + diagnostics -------------------

  @Test
  fun `detailed matches estimateSkew on a known tilt with a sharp peak`() {
    val px = paintStripes(400, 300, 3.5)
    val det = AutoCorrect.estimateSkewDetailed(px, 400, 300)
    assertEquals(AutoCorrect.estimateSkew(px, 400, 300), det.degrees, 1e-9)
    assertEquals(-3.5, det.degrees, 0.5)
    assertTrue("peak ${det.peakRatio} must clear 1.25", det.peakRatio >= AutoCorrect.DESKEW_MIN_PEAK_RATIO)
    assertTrue("mass ${det.darkFraction} must be usable", det.darkFraction in 0.005..0.6)
  }

  @Test
  fun `detailed on a straight page returns zero with a centered sharp peak`() {
    val px = paintStripes(400, 300, 0.0)
    val det = AutoCorrect.estimateSkewDetailed(px, 400, 300)
    assertEquals(0.0, det.degrees, 0.0)
    // The peak is sharp (rows collapse at 0) but centered below the
    // half-degree floor, so no correction applies.
    assertTrue("peak ${det.peakRatio} must be sharp", det.peakRatio >= AutoCorrect.DESKEW_MIN_PEAK_RATIO)
  }

  @Test
  fun `detailed on noise returns zero with a flat peak`() {
    val px = paintNoise(200, 150)
    val det = AutoCorrect.estimateSkewDetailed(px, 200, 150)
    assertEquals(0.0, det.degrees, 0.0)
    assertTrue("peak ${det.peakRatio} must stay below the gate", det.peakRatio < AutoCorrect.DESKEW_MIN_PEAK_RATIO)
  }

  // ---- estimateSkewFine: lower gate, narrow range, halves veto -------

  @Test
  fun `fine resolves a tilt the coarse lattice cannot`() {
    // 1.3° sits between coarse 0.5° steps (best -1.5, err 0.2) but on the
    // fine 0.25° lattice (-1.25, err 0.05). The lower gate additionally
    // fires where coarse abstains (field pages); that regime is validated
    // on real photos by the T22 ship rule (tilt distribution + per-photo
    // no-worsen), where clean synthetic stripes cannot reproduce the
    // diluted-peak regime.
    val px = paintStripes(400, 300, 1.3)
    assertTrue(
      "coarse must miss the 1.3 tilt by a lattice step, got ${AutoCorrect.estimateSkew(px, 400, 300)}",
      kotlin.math.abs(AutoCorrect.estimateSkew(px, 400, 300) + 1.3) >= 0.15
    )
    val fine = AutoCorrect.estimateSkewFine(px, 400, 300)
    assertEquals(-1.3, fine.degrees, 0.1)
    assertTrue("fine peak ${fine.peakRatio} must clear its gate", fine.peakRatio >= AutoCorrect.DESKEW_FINE_MIN_PEAK_RATIO)
  }

  @Test
  fun `fine vetoes when the page halves disagree`() {
    // Spread/curve signature: top half +3, bottom half -3. A global
    // correction would be wrong for both halves.
    val w = 400
    val h = 300
    val top = paintStripes(w, h / 2, 3.0)
    val bot = paintStripes(w, h - h / 2, -3.0)
    val px = IntArray(w * h)
    for (y in 0 until h / 2) for (x in 0 until w) px[y * w + x] = top[y * w + x]
    for (y in h / 2 until h) for (x in 0 until w) px[y * w + x] = bot[(y - h / 2) * w + x]
    assertEquals(0.0, AutoCorrect.estimateSkewFine(px, w, h).degrees, 0.0)
  }

  @Test
  fun `fine returns zero on noise`() {
    val px = paintNoise(200, 150)
    assertEquals(0.0, AutoCorrect.estimateSkewFine(px, 200, 150).degrees, 0.0)
  }

  // ---- full-frame straighten on a decided orientation ----------------

  @Test
  fun `rotation-only result carries the measured residual tilt`() {
    val (px, w, h) = fullFrameTiltedText(2.0)
    // Fixture check: borderless text yields no quad; the classic vote on
    // the same frame still reads the tilted-but-upright page as upright
    // (pronounced), which is what decides the frame measurement.
    val classicVote = PageOrientation.estimate(px, w, h)
    assertEquals(0, classicVote.rotationDegrees)
    assertEquals("upright", classicVote.reason)
    val classic = AutoCorrect.correct(px, w, h)
    assertNull("fixture must yield no quad, got ${classic.quad}", classic.quad)
    assertEquals(0, classic.rotationDegrees)
    val stub = object : AutoCorrect.OrientationModel {
      override fun predict(argb: IntArray, w: Int, h: Int) = guess(0, 0.95f)
    }
    val got = AutoCorrect.correct(px, w, h, orientationModel = stub)
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals(-2.0, got.straightenDegrees, 0.6)
    assertTrue("method must name the estimator, got ${got.straightenMethod}", got.straightenMethod.startsWith("projection"))
  }

  @Test
  fun `orientation abstain keeps zero straighten`() {
    val (px, w, h) = fullFrameTiltedText(2.0)
    // A weak disagreement vetoes the rotation (below the neural-alone
    // threshold): the frame orientation is ambiguous, so no residual can
    // be measured either.
    val stub = object : AutoCorrect.OrientationModel {
      override fun predict(argb: IntArray, w: Int, h: Int) = guess(90, 0.60f)
    }
    val got = AutoCorrect.correct(px, w, h, orientationModel = stub)
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals(0.0, got.straightenDegrees, 0.0)
    assertEquals("none", got.straightenMethod)
  }

  @Test
  fun `no model with pronounced upright still straightens the frame`() {
    val (px, w, h) = fullFrameTiltedText(2.0)
    // Classic-only behavior changes ONLY through the new deskew step:
    // no quad, no model, classic upright -> residual tilt measured.
    val got = AutoCorrect.correct(px, w, h)
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals(-2.0, got.straightenDegrees, 0.6)
    assertTrue(got.straightenMethod.startsWith("projection"))
  }

  // ---- wide range + page mask (full-frame path) -----------------------

  @Test
  fun `wide recovers a twenty-degree tilt on a decided frame`() {
    // A hand-held roll beyond the coarse ±15° range: the abstain-branch
    // neural vote (0 at 0.95) decides the frame, the wide stage fixes it.
    val (px, w, h) = fullFrameTiltedText(20.0)
    val stub = object : AutoCorrect.OrientationModel {
      override fun predict(argb: IntArray, w: Int, h: Int) = guess(0, 0.95f)
    }
    val got = AutoCorrect.correct(px, w, h, orientationModel = stub)
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals(-20.0, got.straightenDegrees, 1.0)
    assertEquals(AutoCorrect.STRAIGHTEN_METHOD_PROJECTION_WIDE, got.straightenMethod)
  }

  /** Tilted text block on a noisy desk, with a mask around the block. */
  private fun maskedDeskBlock(): Pair<Triple<IntArray, Int, Int>, List<EditMath.NPoint>> {
    val w = 480
    val h = 360
    val desk = paintNoise(w, h, seed = 777L)
    val block = fullFrameTiltedText(8.0, 300, 220)
    val ox = 90
    val oy = 70
    val px = desk.copyOf()
    for (y in 0 until 220) for (x in 0 until 300) px[(oy + y) * w + (ox + x)] = block.first[y * 300 + x]
    val mask = listOf(
      EditMath.NPoint(ox.toDouble() / (w - 1), oy.toDouble() / (h - 1)),
      EditMath.NPoint((ox + 299).toDouble() / (w - 1), oy.toDouble() / (h - 1)),
      EditMath.NPoint((ox + 299).toDouble() / (w - 1), (oy + 219).toDouble() / (h - 1)),
      EditMath.NPoint(ox.toDouble() / (w - 1), (oy + 219).toDouble() / (h - 1))
    )
    return Pair(Triple(px, w, h), mask)
  }

  @Test
  fun `masked straighten ignores desk outside the page`() {
    val (img, mask) = maskedDeskBlock()
    val (px, w, h) = img
    // Unmasked the desk noise wins (abstain); masked the block tilt reads.
    val (deg, method) = AutoCorrect.estimateStraightenMasked(px, w, h, mask, wide = true)
    assertEquals(-8.0, deg, 1.0)
    assertTrue(method.startsWith("projection"))
  }

  @Test
  fun `masked halves veto survives the mask`() {
    // Top half +3, bottom half -3 inside the mask: no global fix.
    val w = 400
    val h = 300
    val top = paintStripes(w, h / 2, 3.0)
    val bot = paintStripes(w, h - h / 2, -3.0)
    val px = IntArray(w * h)
    for (y in 0 until h / 2) for (x in 0 until w) px[y * w + x] = top[y * w + x]
    for (y in h / 2 until h) for (x in 0 until w) px[y * w + x] = bot[(y - h / 2) * w + x]
    val mask = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val (deg, _) = AutoCorrect.estimateStraightenMasked(px, w, h, mask, wide = true)
    assertEquals(0.0, deg, 0.0)
  }

  // ---- provenance -----------------------------------------------------

  @Test
  fun `straighten method defaults to none and describe names it`() {
    val r = AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
    assertEquals("none", r.straightenMethod)
    assertTrue(AutoCorrect.describe(r).contains("straightenMethod=none"))
    val tilted = fullFrameTiltedText(2.0)
    val stub = object : AutoCorrect.OrientationModel {
      override fun predict(argb: IntArray, w: Int, h: Int) = guess(0, 0.95f)
    }
    val got = AutoCorrect.correct(tilted.first, tilted.second, tilted.third, orientationModel = stub)
    assertTrue(AutoCorrect.describe(got).contains("straightenMethod=${got.straightenMethod}"))
  }

  // ---- T22 coverage + mask-priority gates (RED) -----------------------

  @Test
  fun `page mask needs a full-page quad`() {
    // A text-lock sliver (small quad) cannot represent the page: the
    // straighten measurement must abstain instead of derotating the
    // whole output by one page side. A full-page quad passes.
    val sliver = EditMath.rectToQuad(0.35, 0.30, 0.30, 0.35)
    assertTrue(AutoCorrect.isPagePlausibleQuad(EditMath.rectToQuad(0.05, 0.05, 0.90, 0.90)))
    assertTrue(!AutoCorrect.isPagePlausibleQuad(sliver))
  }

  @Test
  fun `mask priority prefers a confident whole-page DQ quad`() {
    // DQ first (whole-page bias, orientation-consistent), else a big
    // classic quad, else unmasked (null). A confident DQ wins even over
    // a big classic quad; a weak DQ defers to it; two partial quads
    // abstain to the full frame.
    val page = EditMath.rectToQuad(0.05, 0.05, 0.90, 0.90)
    val sliver = EditMath.rectToQuad(0.35, 0.30, 0.30, 0.35)
    // A whole-page DQ wins even over a big classic quad (no confidence floor).
    assertEquals(page, AutoCorrect.pickStraightenMask(page, sliver))
    // A partial DQ defers to a covering classic quad.
    assertEquals(page, AutoCorrect.pickStraightenMask(sliver, page))
    // Two partial quads abstain to the full frame (null mask).
    assertEquals(null, AutoCorrect.pickStraightenMask(sliver, sliver))
  }

  @Test
  fun `wide vetoes a bimodal spread`() {
    // Top half +3, bottom half -3 (spread/curve signature): no global
    // correction is right for both halves, whatever the peak says.
    val w = 400
    val h = 300
    val top = paintStripes(w, h / 2, 3.0)
    val bot = paintStripes(w, h - h / 2, -3.0)
    val px = IntArray(w * h)
    for (y in 0 until h / 2) for (x in 0 until w) px[y * w + x] = top[y * w + x]
    for (y in h / 2 until h) for (x in 0 until w) px[y * w + x] = bot[(y - h / 2) * w + x]
    assertEquals(0.0, AutoCorrect.estimateSkewWide(px, w, h).degrees, 0.0)
  }
}
