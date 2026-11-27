package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5/T6 S5-S6 (D5 agreement precedent, D8): conservative hull policy for
 * the optional page-corner model ([AutoCorrect.CornerModel], P4
 * "conservative hull").
 *
 * Policy: the classic accepted quad (existing gate) AND model confidence
 * >= [AutoCorrect.CORNER_MODEL_THRESHOLD] AND quad IoU >=
 * [AutoCorrect.CORNER_AGREEMENT_IOU] -> the applied quad is the hull of
 * both reduced to a quad (it must contain both quads; re-validated with
 * [AutoCorrect.acceptQuad], abstain when the fit fails). Otherwise, when
 * a corner model is present but they do not agree -> NO quad (the "no
 * correction" result exactly as when classic finds nothing, so trims and
 * orientation are not applied either). S6: ambiguity keeps the original.
 *
 * Failure semantics (documented in [AutoCorrect.correct]): a model that
 * returns null or throws (including [Error]) behaves as model absent
 * (classic as today) — a broken model must not change behavior. A
 * low-confidence vote from a present model is ambiguity, not failure, so
 * it abstains instead of falling back to classic.
 *
 * Compatibility: with `cornerModel == null` the decision is identical to
 * the model-less call ([null corner model equals the default call] pins
 * it directly).
 */
class AutoCorrectCornerModelTest {

  private fun paintPage(w: Int, h: Int, quad: List<EditMath.NPoint>): IntArray {
    val px = IntArray(w * h) { 0xFF202020.toInt() }
    for (y in 0 until h) {
      for (x in 0 until w) {
        val nx = x.toDouble() / (w - 1)
        val ny = y.toDouble() / (h - 1)
        var sign = 0
        var inside = true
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
            else if (sign != s) {
              inside = false
              break
            }
          }
        }
        if (inside) px[y * w + x] = 0xFFFFFFFF.toInt()
      }
    }
    return px
  }

  private fun pageWithQuad(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val want = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    return Triple(paintPage(w, h, want), w, h)
  }

  private fun guess(
    quad: List<EditMath.NPoint>,
    confidence: Double,
    id: String = "docquadnet-256"
  ) = AutoCorrect.CornerGuess(
    quad = quad,
    confidence = confidence,
    modelId = id,
    modelVersion = "a72a7cf",
    modelSha256 = "f0f2f52d"
  )

  private fun expand(quad: List<EditMath.NPoint>, f: Double): List<EditMath.NPoint> {
    val cx = quad.sumOf { it.x } / 4.0
    val cy = quad.sumOf { it.y } / 4.0
    return quad.map { p -> EditMath.NPoint(cx + (p.x - cx) * f, cy + (p.y - cy) * f) }
  }

  private fun shrink(quad: List<EditMath.NPoint>, f: Double): List<EditMath.NPoint> {
    val cx = quad.sumOf { it.x } / 4.0
    val cy = quad.sumOf { it.y } / 4.0
    return quad.map { p -> EditMath.NPoint(cx + (p.x - cx) * f, cy + (p.y - cy) * f) }
  }

  /** Boundary-inclusive point-in-quad (same semantics as production). */
  private fun pointInQuad(p: EditMath.NPoint, quad: List<EditMath.NPoint>): Boolean {
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val cross = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
      if (kotlin.math.abs(cross) <= 1e-9 &&
        p.x >= minOf(a.x, b.x) - 1e-9 && p.x <= maxOf(a.x, b.x) + 1e-9 &&
        p.y >= minOf(a.y, b.y) - 1e-9 && p.y <= maxOf(a.y, b.y) + 1e-9
      ) return true
    }
    var inside = false
    var j = 3
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[j]
      if ((a.y > p.y) != (b.y > p.y) &&
        p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x
      ) inside = !inside
      j = i
    }
    return inside
  }

  @Test
  fun `null corner model equals the default call`() {
    val (px, w, h) = pageWithQuad()
    val a = AutoCorrect.correct(px, w, h)
    val b = AutoCorrect.correct(px, w, h, cornerModel = null)
    assertEquals(a, b)
    assertEquals("none", b.cornerSource)
    assertFalse(b.cornerConsulted)
    assertNull(b.cornerModelId)
  }

  @Test
  fun `null corner model equals the default call on blank input too`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertEquals(
      AutoCorrect.correct(blank, w, h),
      AutoCorrect.correct(blank, w, h, cornerModel = null)
    )
  }

  @Test
  fun `agreeing model applies a hull containing both quads`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val classicQuad = classic.quad!!
    // Slightly larger quad: near-perfect agreement, hull = the model quad.
    val modelQuad = expand(classicQuad, 1.04)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) }
    )
    assertNotNull("agreement must apply a quad", got.quad)
    assertEquals("classic+model-hull", got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertEquals("docquadnet-256", got.cornerModelId)
    assertEquals(0.9, got.cornerModelConfidence, 1e-9)
    assertNotNull(got.cornerAgreementIoU)
    assertTrue("IoU ${got.cornerAgreementIoU} must clear 0.80", got.cornerAgreementIoU!! >= 0.80)
    // The decided hull contains both quads (the downstream trim may
    // fold dark background bands into the final corners, like it does
    // for classic quads; the S6 guarantee is decided here).
    val hull = AutoCorrect.hullQuadFor(classicQuad, modelQuad)
    assertNotNull("agreement must fit a hull quad", hull)
    for (p in classicQuad + modelQuad) {
      assertTrue("hull $hull must contain $p", pointInQuad(p, hull!!))
    }
  }

  @Test
  fun `quadIoU is 1 for identical quads and 1 over 3 for half overlap`() {
    val unit = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    assertEquals(1.0, AutoCorrect.quadIoU(unit, unit), 1e-9)
    val shifted = unit.map { p -> EditMath.NPoint(p.x + 0.2, p.y) }
    // inter 0.4 x 0.6, union 0.36 x 2 - 0.24 -> 1/2 (raster tolerance).
    assertEquals(0.5, AutoCorrect.quadIoU(unit, shifted), 0.02)
    val disjoint = listOf(
      EditMath.NPoint(0.85, 0.85),
      EditMath.NPoint(0.95, 0.85),
      EditMath.NPoint(0.95, 0.95),
      EditMath.NPoint(0.85, 0.95)
    )
    assertEquals(0.0, AutoCorrect.quadIoU(unit, disjoint), 1e-9)
  }

  @Test
  fun `hullQuadFor keeps a strictly inside model quad on the classic corners`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val classicQuad = classic.quad!!
    // Shrunk model: the per-corner outermost choice is the classic
    // quad itself, which the pipeline warps exactly like today.
    val modelQuad = shrink(classicQuad, 0.97)
    val hull = AutoCorrect.hullQuadFor(classicQuad, modelQuad)
    assertNotNull(hull)
    for (p in classicQuad + modelQuad) {
      assertTrue("hull $hull must contain $p", pointInQuad(p, hull!!))
    }
  }

  @Test
  fun `hull path skips trim folding so the quad never shrinks`() {
    // The P4 guarantee ("never smaller than either quad") dies if the
    // downstream trim folds desk-amplified margins back in: the warped
    // hull carries dark desk strips, and the trim would eat past them
    // into blank paper. S6 prefers the excess background.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val modelQuad = expand(classic.quad!!, 1.04)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) }
    )
    assertEquals("classic+model-hull", got.cornerSource)
    assertTrue("hull trim must stay zero", got.trim.isZero())
    assertTrue("hull folded trim must stay zero", got.appliedTrim.isZero())
    assertTrue("hull skin trim must stay zero", got.skinTrim.isZero())
  }

  @Test
  fun `wild model quad falls back to the classic decision`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    assertNotNull(expected.quad)
    val wild = listOf(
      EditMath.NPoint(-5.0, -5.0),
      EditMath.NPoint(5.0, -5.0),
      EditMath.NPoint(5.0, 5.0),
      EditMath.NPoint(-5.0, 5.0)
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(wild, 0.99) }
    )
    // Invalid guess = model failure = model absent.
    assertEquals(expected.quad, got.quad)
    assertEquals("none", got.cornerSource)
    assertNull(got.cornerModelId)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `shrunk agreeing model still contains the classic quad`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val classicQuad = classic.quad!!
    // Slightly smaller quad: agreement holds, the hull must still
    // contain the (larger) classic quad — S6 prefers excess background.
    val modelQuad = shrink(classicQuad, 0.97)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.85) }
    )
    assertNotNull("agreement must apply a quad", got.quad)
    assertEquals("classic+model-hull", got.cornerSource)
    for (p in classicQuad + modelQuad) {
      assertTrue("hull must contain $p", pointInQuad(p, got.quad!!))
    }
  }

  @Test
  fun `disagreeing model abstains with no correction at all`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    // Far-inside quad: confident but disagreeing (IoU well below 0.80).
    val inside = shrink(classic.quad!!, 0.55)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inside, 0.9) }
    )
    // The "no correction" result exactly as when classic finds nothing:
    // no quad, and therefore no trims, no straightening, no rotation.
    assertNull(got.quad)
    assertEquals(0.0, got.straightenDegrees, 0.0)
    assertTrue(got.trim.isZero())
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    // Corner provenance records the ambiguity (S6/D8).
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertEquals("docquadnet-256", got.cornerModelId)
    assertNotNull(got.cornerAgreementIoU)
    assertTrue(got.cornerAgreementIoU!! < 0.80)
  }

  @Test
  fun `low confidence model abstains instead of falling back to classic`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    // Low confidence with IoU below the high-agreement gate (0.90): ambiguity,
    // not failure. Identical quads (IoU=1.0) with low confidence now hull via
    // the HI path (see `high agreement with low model confidence still applies
    // hull`); this test uses an inner quad (IoU in [0.80,0.90)) to pin the
    // genuine-abstain case. Field50 00013 (IoU 0.91, DQ 0.13) is the HI rescue.
    val inner = shrink(classic.quad!!, 0.92)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.3) }
    )
    assertNull("low confidence must abstain, not apply classic", got.quad)
    assertEquals(0, got.rotationDegrees)
    assertTrue(got.trim.isZero())
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `model returning null behaves like the classic decision`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> null }
    )
    assertEquals(expected.quad, got.quad)
    assertEquals(expected.confidence, got.confidence, 0.0)
    assertEquals(expected.rotationDegrees, got.rotationDegrees)
    assertEquals("none", got.cornerSource)
    assertNull(got.cornerModelId)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `throwing model never escapes and behaves like the classic decision`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val bomb = AutoCorrect.CornerModel { _, _, _: Int -> throw RuntimeException("ort missing") }
    val got = AutoCorrect.correct(px, w, h, cornerModel = bomb)
    assertEquals(expected.quad, got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `model failing with an Error never escapes and behaves like the classic decision`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val missing = AutoCorrect.CornerModel { _, _, _: Int ->
      throw NoClassDefFoundError("ai/onnxruntime/OrtEnvironment")
    }
    val got = AutoCorrect.correct(px, w, h, cornerModel = missing)
    assertEquals(expected.quad, got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `model fires but classic finds nothing abstains`() {
    // Low-confidence rescue candidate: below CORNER_RESCUE_THRESHOLD,
    // so P4+rescue still abstains (S6). High-confidence classic-absent
    // frames now rescue (see rescue tests below).
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull(AutoCorrect.correct(blank, w, h).quad)
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.3) }
    )
    assertNull(got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  // T9 rescue RED: P4 + DocQuad-alone rescue when classic finds no quad.
  // Policy: classic null + DQ conf >= 0.80 + outset 1% quad passing acceptQuad
  // -> apply rescue quad (source "model-rescue"), no trim folding.
  // These fail before the rescue implementation (P4 abstains instead).

  @Test
  fun `rescue applies when classic finds nothing and DQ is confident`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull(AutoCorrect.correct(blank, w, h).quad)
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.85) }
    )
    assertNotNull("rescue must apply a quad when classic is absent", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertEquals("docquadnet-256", got.cornerModelId)
    assertEquals(0.85, got.cornerModelConfidence, 1e-9)
    assertEquals(1.0, got.cornerOutsetPct, 1e-9)
    assertNull("rescue has no classic quad to agree with", got.cornerAgreementIoU)
    assertTrue("rescue trim must stay zero", got.trim.isZero())
    assertTrue("rescue folded trim must stay zero", got.appliedTrim.isZero())
    assertTrue(AutoCorrect.describe(got).contains("model-rescue"))
  }

  @Test
  fun `rescue gate is 0_80`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val below = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.79) }
    )
    assertNull("DQ 0.79 must abstain below the rescue gate", below.quad)
    assertEquals("none", below.cornerSource)
    val at = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.80) }
    )
    assertNotNull("DQ 0.80 must rescue", at.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, at.cornerSource)
  }

  @Test
  fun `rescue outset expands the DQ quad`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) }
    )
    assertNotNull(got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
    val dqArea = EditMath.quadArea(modelQuad)
    val rescueArea = EditMath.quadArea(got.quad!!)
    assertTrue("outset 1% must grow the quad: $rescueArea > $dqArea", rescueArea > dqArea)
    for (p in modelQuad) {
      assertTrue("rescue $got must contain DQ corner $p", pointInQuad(p, got.quad!!))
    }
  }

  @Test
  fun `rescue does not fire when classic is present but disagrees`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val inside = shrink(classic.quad!!, 0.55)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inside, 0.95) }
    )
    // Disagreement with a present classic quad abstains (S6); the rescue
    // is only for classic-absent frames, never a disagree override.
    assertNull(got.quad)
    assertEquals("none", got.cornerSource)
    assertEquals(0.0, got.cornerOutsetPct, 0.0)
  }

  @Test
  fun `rescue wild quad abstains like a model failure`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val wild = listOf(
      EditMath.NPoint(-5.0, -5.0),
      EditMath.NPoint(5.0, -5.0),
      EditMath.NPoint(5.0, 5.0),
      EditMath.NPoint(-5.0, 5.0)
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(wild, 0.99) }
    )
    assertNull(got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `high agreement with low model confidence still applies hull`() {
    // Field50 00013: classic+DQ agree at IoU 0.91 with DQ 0.13 (<0.5).
    // P4 abstains; P6 (IoU>=0.90, no DQ floor) must hull (outer, S6-safe).
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(classic.quad!!, 0.13) }
    )
    assertNotNull("IoU=1.0 with DQ 0.13 must hull, not abstain", got.quad)
    assertEquals("classic+model-hull", got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertEquals(0.13, got.cornerModelConfidence, 1e-9)
    assertNotNull(got.cornerAgreementIoU)
    assertTrue("IoU must clear 0.90", got.cornerAgreementIoU!! >= 0.90)
  }

  @Test
  fun `just below high agreement with low confidence still abstains`() {
    // Same low confidence (0.13) but IoU below 0.90: ambiguity, abstain.
    // Uses a shrunk quad with IoU in [0.80,0.90): P4 needs DQ>=0.5, P6 needs >=0.90.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val inner = shrink(classic.quad!!, 0.92)
    val probe = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.9) }
    )
    // Pin the fixture: high-conf inner must agree with IoU in [0.80,0.90).
    // If the fixture drifts (IoU>=0.90 or <0.80), the test below is void.
    assertNotNull(probe.cornerAgreementIoU)
    val iou = probe.cornerAgreementIoU!!
    assertTrue("fixture IoU $iou must be in [0.80,0.90) for a boundary test", iou >= 0.80 && iou < 0.90)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.13) }
    )
    assertNull("IoU<0.90 with DQ 0.13 must abstain", got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  /** Convex-hull area of points (Andrew monotone chain + shoelace). */
  private fun convexHullArea(pts: List<EditMath.NPoint>): Double {
    if (pts.size < 3) return 0.0
    val sorted = pts.sortedWith(compareBy({ it.x }, { it.y }))
    fun cross(o: EditMath.NPoint, a: EditMath.NPoint, b: EditMath.NPoint): Double =
      (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    val lower = mutableListOf<EditMath.NPoint>()
    for (p in sorted) {
      while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 1e-12) {
        lower.removeAt(lower.size - 1)
      }
      lower.add(p)
    }
    val upper = mutableListOf<EditMath.NPoint>()
    for (p in sorted.asReversed()) {
      while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 1e-12) {
        upper.removeAt(upper.size - 1)
      }
      upper.add(p)
    }
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    val hull = lower + upper
    var sum = 0.0
    for (i in hull.indices) {
      val a = hull[i]
      val b = hull[(i + 1) % hull.size]
      sum += a.x * b.y - b.x * a.y
    }
    return kotlin.math.abs(sum) / 2.0
  }

  @Test
  fun `hull outset expands the agreement quad and is recorded`() {
    // D6 step 4: the hull/agreement quad carries an outward outset (% of
    // the page diagonal, same helper as the rescue outset, clamped to the
    // frame). The outset quad must still contain both input quads and is
    // recorded in provenance (cornerOutsetPct).
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val inner = shrink(classic.quad!!, 0.96)
    val flat = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.80, rescueOutsetPct = 1.0,
      hullOutsetPct = 0.0
    )
    val wide = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.80, rescueOutsetPct = 1.0,
      hullOutsetPct = 2.0
    )
    val ref = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.9) },
      cropPolicy = flat
    )
    assertNotNull("flat outset 0 must hull", ref.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, ref.cornerSource)
    assertEquals(0.0, ref.cornerOutsetPct, 1e-9)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.9) },
      cropPolicy = wide
    )
    assertNotNull("outset 2 must hull", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, got.cornerSource)
    assertEquals(2.0, got.cornerOutsetPct, 1e-9)
    assertTrue(
      "outset quad must be larger: " +
        "${EditMath.quadArea(got.quad!!)} > ${EditMath.quadArea(ref.quad!!)}",
      EditMath.quadArea(got.quad!!) > EditMath.quadArea(ref.quad!!)
    )
    val hull = AutoCorrect.hullQuadFor(classic.quad!!, inner)
    assertNotNull(hull)
    for (p in classic.quad!! + inner) {
      assertTrue("outset quad ${got.quad} must contain $p", pointInQuad(p, got.quad!!))
    }
    for (p in got.quad!!) {
      assertTrue("outset quad must clamp to the frame: $p", p.x in 0.0..1.0 && p.y in 0.0..1.0)
    }
  }

  @Test
  fun `hull outset failing the gate falls back to the unexpanded hull`() {
    // A huge outset pushes the hull past the area/full-frame gate: the
    // unexpanded hull still applies (what 0.1.0 applied) with no outset
    // recorded, instead of abstaining away a valid agreement crop.
    // 0.1.3 regression: this abstained on every large page regardless
    // of the slider level (rotation applied, crop never did).
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    val huge = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.80, rescueOutsetPct = 1.0,
      hullOutsetPct = 30.0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(classic.quad!!, 0.9) },
      cropPolicy = huge
    )
    assertNotNull("outset-only failure must keep the hull, not abstain", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, got.cornerSource)
    assertEquals(0.0, got.cornerOutsetPct, 1e-9)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `crop policy levels map to the measured presets`() {
    // D6 step 2/3: the 5-position «Recorte automático» slider. L1 is P4
    // only (HI + rescue off via null = unreachable), L3 is the current
    // measured gates (== CropPolicy() defaults), L5 the most permissive.
    // L1-L3 keep the 2.4% hull outset; L4/L5 tighten only the outset
    // (1.5/0.5): the slider also regulates the margin, so Decidido crops
    // tighter at an explicit book-margin cost. Out-of-range levels clamp.
    val l1 = AutoCorrect.CropPolicy.fromLevel(1)
    assertEquals(0.80, l1.agreementIou, 0.0)
    assertEquals(0.50, l1.modelMinConf, 0.0)
    assertNull("L1 must switch the high-agreement path off", l1.highAgreementIou)
    assertNull("L1 must switch the rescue off", l1.rescueThreshold)
    assertEquals(1.0, l1.rescueOutsetPct, 0.0)
    assertEquals(2.4, l1.hullOutsetPct, 0.0)
    val l2 = AutoCorrect.CropPolicy.fromLevel(2)
    assertEquals(0.80, l2.agreementIou, 0.0)
    assertEquals(0.50, l2.modelMinConf, 0.0)
    assertEquals(0.93, l2.highAgreementIou!!, 0.0)
    assertEquals(0.80, l2.rescueThreshold!!, 0.0)
    assertEquals(2.4, l2.hullOutsetPct, 0.0)
    val l3 = AutoCorrect.CropPolicy.fromLevel(3)
    assertEquals("L3 must equal the policy defaults", l3, AutoCorrect.CropPolicy())
    assertEquals(AutoCorrect.CORNER_AGREEMENT_IOU, l3.agreementIou, 0.0)
    assertEquals(AutoCorrect.CORNER_MODEL_THRESHOLD.toDouble(), l3.modelMinConf, 0.0)
    assertEquals(AutoCorrect.CORNER_AGREEMENT_IOU_HI, l3.highAgreementIou!!, 0.0)
    assertEquals(AutoCorrect.CORNER_RESCUE_THRESHOLD, l3.rescueThreshold!!, 0.0)
    assertEquals(AutoCorrect.CORNER_RESCUE_OUTSET_PCT, l3.rescueOutsetPct, 0.0)
    assertEquals(AutoCorrect.CORNER_HULL_OUTSET_PCT, l3.hullOutsetPct, 0.0)
    val l4 = AutoCorrect.CropPolicy.fromLevel(4)
    assertEquals(0.80, l4.agreementIou, 0.0)
    assertEquals(0.50, l4.modelMinConf, 0.0)
    assertEquals(0.88, l4.highAgreementIou!!, 0.0)
    assertEquals(0.80, l4.rescueThreshold!!, 0.0)
    assertEquals(1.5, l4.hullOutsetPct, 0.0)
    assertEquals(AutoCorrect.CORNER_HULL_OUTSET_L4_PCT, l4.hullOutsetPct, 0.0)
    val l5 = AutoCorrect.CropPolicy.fromLevel(5)
    assertEquals(0.80, l5.agreementIou, 0.0)
    assertEquals(0.50, l5.modelMinConf, 0.0)
    assertEquals(0.88, l5.highAgreementIou!!, 0.0)
    assertEquals(0.75, l5.rescueThreshold!!, 0.0)
    assertEquals(0.5, l5.hullOutsetPct, 0.0)
    assertEquals(AutoCorrect.CORNER_HULL_OUTSET_L5_PCT, l5.hullOutsetPct, 0.0)
    // Monotonic margin: Prudente leaves the widest strip, Decidido the tightest.
    assertTrue(l1.hullOutsetPct >= l2.hullOutsetPct)
    assertTrue(l2.hullOutsetPct >= l3.hullOutsetPct)
    assertTrue(l3.hullOutsetPct >= l4.hullOutsetPct)
    assertTrue(l4.hullOutsetPct >= l5.hullOutsetPct)
    assertEquals(AutoCorrect.CropPolicy.fromLevel(1), AutoCorrect.CropPolicy.fromLevel(0))
    assertEquals(AutoCorrect.CropPolicy.fromLevel(1), AutoCorrect.CropPolicy.fromLevel(-4))
    assertEquals(AutoCorrect.CropPolicy.fromLevel(5), AutoCorrect.CropPolicy.fromLevel(6))
    assertEquals(AutoCorrect.CropPolicy.fromLevel(5), AutoCorrect.CropPolicy.fromLevel(99))
  }

  @Test
  fun `null high agreement disables the low confidence hull`() {
    // Identical quads (IoU 1.0) with DQ 0.13: the default HI path hulls;
    // with highAgreementIou null the low-confidence vote is ambiguity.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val noHi = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = null, rescueThreshold = 0.80, rescueOutsetPct = 1.0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(classic.quad!!, 0.13) },
      cropPolicy = noHi
    )
    assertNull("HI off must abstain on DQ 0.13", got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `custom model floor applies where the default abstains`() {
    // Shrink 0.92 pins IoU in [0.80, 0.90): DQ 0.4 clears neither the
    // default 0.5 floor nor the 0.90 HI gate; a 0.3 floor hulls.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val inner = shrink(classic.quad!!, 0.92)
    val lowFloor = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.30,
      highAgreementIou = null, rescueThreshold = null, rescueOutsetPct = 1.0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.4) },
      cropPolicy = lowFloor
    )
    assertNotNull("custom floor 0.3 must hull on DQ 0.4", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, got.cornerSource)
    val probe = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.4) }
    )
    assertNull("defaults must abstain on DQ 0.4 below HI", probe.quad)
  }

  @Test
  fun `stricter agreement gate abstains where the default hulls`() {
    // Shrink 0.92 pins IoU in [0.80, 0.90): the default 0.80 gate hulls
    // a confident vote; a 0.95 gate (HI off) abstains.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val inner = shrink(classic.quad!!, 0.92)
    val strict = AutoCorrect.CropPolicy(
      agreementIou = 0.95, modelMinConf = 0.50,
      highAgreementIou = null, rescueThreshold = null, rescueOutsetPct = 1.0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.9) },
      cropPolicy = strict
    )
    assertNull("0.95 gate must abstain below it", got.quad)
    assertEquals("none", got.cornerSource)
    val probe = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(inner, 0.9) }
    )
    assertNotNull("defaults must hull this confident agreement", probe.quad)
    assertTrue(probe.cornerAgreementIoU!! < 0.95)
  }

  @Test
  fun `custom rescue threshold rescues where the default abstains`() {
    // Classic finds nothing: DQ 0.75 clears a 0.70 rescue gate but not
    // the default 0.80 one.
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val eager = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.70, rescueOutsetPct = 1.0
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.75) },
      cropPolicy = eager
    )
    assertNotNull("custom rescue 0.70 must fire on DQ 0.75", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
    assertEquals(1.0, got.cornerOutsetPct, 1e-9)
    val probe = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.75) }
    )
    assertNull("defaults must abstain below rescue 0.80", probe.quad)
  }

  @Test
  fun `custom rescue outset is recorded and grows the quad`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.2, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.8, 0.8),
      EditMath.NPoint(0.2, 0.8)
    )
    val wide = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.80, rescueOutsetPct = 2.0
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) },
      cropPolicy = wide
    )
    assertNotNull(got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
    assertEquals(2.0, got.cornerOutsetPct, 1e-9)
    val reference = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) }
    )
    assertNotNull(reference.quad)
    assertTrue(
      "outset 2% must grow past outset 1%: " +
        "${EditMath.quadArea(got.quad!!)} > ${EditMath.quadArea(reference.quad!!)}",
      EditMath.quadArea(got.quad!!) > EditMath.quadArea(reference.quad!!)
    )
  }

  @Test
  fun `explicit policy with null model equals the default call`() {
    // No model, no policy effect: the model-less path stays
    // byte-identical whatever the level.
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = null,
      cropPolicy = AutoCorrect.CropPolicy.fromLevel(5)
    )
    assertEquals(expected, got)
    assertEquals("none", got.cornerSource)
    assertFalse(got.cornerConsulted)
  }

  private fun bboxArea(pts: List<EditMath.NPoint>): Double {
    val minX = pts.minOf { it.x }
    val maxX = pts.maxOf { it.x }
    val minY = pts.minOf { it.y }
    val maxY = pts.maxOf { it.y }
    return (maxX - minX) * (maxY - minY)
  }

  /** Rotated square (perspective-free rotation): corners at base + k*90 deg. */
  private fun rotatedQuad(cx: Double, cy: Double, r: Double, baseDeg: Double): List<EditMath.NPoint> {
    return (0 until 4).map { k ->
      val a = Math.toRadians(baseDeg + k * 90.0)
      EditMath.NPoint(cx + r * kotlin.math.cos(a), cy + r * kotlin.math.sin(a))
    }
  }

  @Test
  fun `tight hull of rotated quads contains both within 1_05x hull area`() {
    // ~20-degree rotated squares: the per-corner min/max fit rarely
    // contains both, so the old code fell back to the axis-aligned bbox
    // (far looser than the convex hull). The tight fit must contain
    // all eight corners with area <= 1.05x the convex-hull area.
    val classic = rotatedQuad(0.5, 0.5, 0.30, 20.0)
    val model = rotatedQuad(0.52, 0.49, 0.31, 24.0)
    val hull = AutoCorrect.hullQuadFor(classic, model)
    assertNotNull("tight fit must exist for agreeing rotated quads", hull)
    for (p in classic + model) {
      assertTrue("tight hull $hull must contain $p", pointInQuad(p, hull!!))
    }
    val hullArea = convexHullArea(classic + model)
    val fitArea = EditMath.quadArea(hull!!)
    assertTrue(
      "tight hull area $fitArea must be within 1.05x convex-hull area $hullArea",
      fitArea <= 1.05 * hullArea
    )
    // The bbox fallback would be far looser here: pin that it was not used.
    val boxArea = bboxArea(classic + model)
    assertTrue(
      "tight hull area $fitArea must beat the bbox area $boxArea on rotated quads",
      fitArea < boxArea
    )
  }

  @Test
  fun `tight hull of perspective quads contains both within 1_05x hull area`() {
    // Keystone trapezoid (top edge shifted right) plus a shifted model
    // quad: mixed-corner picks self-intersect or leak, the old code fell
    // back to the bbox. The tight fit must contain all eight corners
    // with area <= 1.05x the convex-hull area.
    val classic = listOf(
      EditMath.NPoint(0.35, 0.20),
      EditMath.NPoint(0.75, 0.25),
      EditMath.NPoint(0.70, 0.85),
      EditMath.NPoint(0.30, 0.80)
    )
    val model = listOf(
      EditMath.NPoint(0.33, 0.22),
      EditMath.NPoint(0.78, 0.24),
      EditMath.NPoint(0.73, 0.87),
      EditMath.NPoint(0.28, 0.82)
    )
    val hull = AutoCorrect.hullQuadFor(classic, model)
    assertNotNull("tight fit must exist for agreeing perspective quads", hull)
    for (p in classic + model) {
      assertTrue("tight hull $hull must contain $p", pointInQuad(p, hull!!))
    }
    val hullArea = convexHullArea(classic + model)
    val fitArea = EditMath.quadArea(hull!!)
    assertTrue(
      "tight hull area $fitArea must be within 1.05x convex-hull area $hullArea",
      fitArea <= 1.05 * hullArea
    )
  }

  @Test
  fun `field spread pair keeps the tight fit instead of the frame box`() {
    // field50 00015 (spread): unfolded classic nearly frames the page,
    // liveDQ sits slightly inside/above. Production takes the near-axis
    // bbox here; the tight diagonal fit must validate instead (or the
    // test documents the exact step where it bails: picked / expand).
    val denX = 1528.0
    val denY = 2038.0
    val classicPx = listOf(
      doubleArrayOf(123.6, 147.0),
      doubleArrayOf(1438.8, 44.6),
      doubleArrayOf(1434.0, 1941.2),
      doubleArrayOf(128.3, 2038.0)
    )
    val modelPx = listOf(
      doubleArrayOf(175.1, 139.3),
      doubleArrayOf(1256.7, 230.9),
      doubleArrayOf(1324.1, 1693.8),
      doubleArrayOf(178.4, 1769.2)
    )
    val classic = classicPx.map { EditMath.NPoint(it[0] / denX, it[1] / denY) }
    val model = modelPx.map { EditMath.NPoint(it[0] / denX, it[1] / denY) }
    val hull = AutoCorrect.hullQuadFor(classic, model)
    assertNotNull("hull must exist, got null", hull)
    for (p in classic + model) {
      assertTrue("hull $hull must contain $p", pointInQuad(p, hull!!))
    }
    val fitArea = EditMath.quadArea(hull!!)
    val boxArea = bboxArea(classic + model)
    assertTrue(
      "tight hull area $fitArea must beat the bbox area $boxArea",
      fitArea < boxArea
    )
  }
}
