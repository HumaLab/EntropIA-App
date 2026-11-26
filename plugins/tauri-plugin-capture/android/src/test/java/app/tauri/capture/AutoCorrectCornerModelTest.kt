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
    // Good quad, but below the apply gate: ambiguity, not failure.
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(classic.quad!!, 0.3) }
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
}
