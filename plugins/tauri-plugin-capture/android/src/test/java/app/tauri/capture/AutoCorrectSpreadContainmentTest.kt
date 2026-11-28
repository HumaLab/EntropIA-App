package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T13b S5/S6/S8: containment-rescue corner rule (C1, measured over
 * field50 + capturas + agn1912: the only candidate that passes the harm
 * rule at every level L1-L5 on every set while adding spread crops).
 *
 * Rule: the classic quad cleared its production gate
 * ([AutoCorrect.QUAD_MIN_CONFIDENCE]) but disagrees with the model quad,
 * AND the classic sits inside the model quad
 * (inter(classic,model)/area(classic) >= 0.95,
 * area(classic)/area(model) < 0.85 — the text-lock signature: the small
 * classic locked onto the text block inside the true page the confident
 * model found) AND the model confidence reaches
 * [AutoCorrect.CORNER_CONTAINMENT_DQ_MIN] (0.70) -> the outset model
 * quad applies (source "model-containment", outset
 * [AutoCorrect.CropPolicy.hullOutsetPct], same accept-gate + outset-only
 * fallback contract as the hull/rescue paths, no trim folding: S6
 * prefers the excess background). Anything else abstains exactly like a
 * disagreement (S6: ambiguity keeps the original).
 *
 * RED-first: the firing tests fail before the implementation (the
 * disagreement abstains); the guard tests pin the abstain contract.
 */
class AutoCorrectSpreadContainmentTest {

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
  fun `contained confident model applies the outset DQ quad`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must yield a classic quad", classic.quad)
    // Outer model (1.15x): IoU ~0.76, genuine disagreement, while the
    // classic sits fully inside (coverage 1.0, area ratio ~0.76).
    val outer = expand(classic.quad!!, 1.15)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(outer, 0.76) }
    )
    assertNotNull("containment must apply the DQ quad", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_CONTAINMENT, got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertEquals("docquadnet-256", got.cornerModelId)
    assertEquals(0.76, got.cornerModelConfidence, 1e-9)
    assertNotNull(got.cornerAgreementIoU)
    assertTrue("must disagree, else the hull path owns it", got.cornerAgreementIoU!! < 0.80)
    assertEquals(AutoCorrect.CORNER_HULL_OUTSET_PCT, got.cornerOutsetPct, 1e-9)
    // S6: the applied quad is never smaller than the model quad, and no
    // trim folds back into it.
    for (p in outer) {
      assertTrue("applied $got must contain DQ corner $p", pointInQuad(p, got.quad!!))
    }
    assertTrue("containment trim must stay zero", got.trim.isZero())
    assertTrue("containment folded trim must stay zero", got.appliedTrim.isZero())
    assertTrue("containment skin trim must stay zero", got.skinTrim.isZero())
  }

  @Test
  fun `containment fires at exactly 0_70`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val outer = expand(classic.quad!!, 1.15)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(outer, 0.70) }
    )
    assertNotNull("DQ 0.70 must containment-apply", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_CONTAINMENT, got.cornerSource)
  }

  @Test
  fun `containment gate is 0_70`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val outer = expand(classic.quad!!, 1.15)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(outer, 0.69) }
    )
    assertNull("DQ 0.69 must abstain below the containment gate", got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `partial overlap abstains on the coverage guard`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    // Bigger but shifted: area ratio passes (< 0.85) while ~14% of the
    // classic sticks out (coverage < 0.95) — not containment, abstain.
    // (Shift 0.10 keeps every corner inside the frame, so the guess
    // stays valid and the abstain can only come from the coverage guard.
    // IoU stays well below the 0.80 agreement gate either way.)
    val shifted = expand(classic.quad!!, 1.2).map { p ->
      EditMath.NPoint((p.x + 0.10).coerceIn(0.0, 1.0), p.y)
    }
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(shifted, 0.9) }
    )
    assertNull("partial overlap must abstain, not containment-apply", got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `null containment threshold switches the rule off`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val outer = expand(classic.quad!!, 1.15)
    val off = AutoCorrect.CropPolicy(containmentThreshold = null)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(outer, 0.76) },
      cropPolicy = off
    )
    assertNull("opt-out must abstain like a disagreement", got.quad)
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
  }

  @Test
  fun `null corner model stays byte-identical whatever the policy`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = null,
      cropPolicy = AutoCorrect.CropPolicy(containmentThreshold = 0.70)
    )
    assertEquals(expected, got)
    assertEquals("none", got.cornerSource)
    assertFalse(got.cornerConsulted)
  }
}
