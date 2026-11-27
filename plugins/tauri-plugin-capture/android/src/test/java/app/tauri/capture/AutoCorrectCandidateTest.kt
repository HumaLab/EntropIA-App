package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T12 A S5-S6: best-candidate quad on policy abstain (additive).
 *
 * When the corner policy abstains (disagreement, failed fit, weak
 * rescue), the native side still returns the best candidate quad —
 * preferring the agreement hull, else the classic quad, else a
 * confident DocQuad guess — flagged with its source and confidence.
 * The editor button («Corregir automáticamente») loads it in
 * Perspectiva mode with a «poca seguridad» notice; the background
 * auto-correct never applies it ([Result.quad] stays null, so
 * [hasAutoCorrection]-style checks ignore it). Classic mode and
 * no-model paths stay byte-identical (candidate fields null/0).
 */
class AutoCorrectCandidateTest {

  private fun pageQuad() = listOf(
    EditMath.NPoint(0.20, 0.15),
    EditMath.NPoint(0.82, 0.22),
    EditMath.NPoint(0.75, 0.88),
    EditMath.NPoint(0.12, 0.80)
  )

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

  private fun guess(quad: List<EditMath.NPoint>, confidence: Double) =
    AutoCorrect.CornerGuess(
      quad = quad,
      confidence = confidence,
      modelId = "docquadnet-256",
      modelVersion = "a72a7cf",
      modelSha256 = "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a"
    )

  @Test
  fun `near miss abstain proposes the hull candidate`() {
    // Overlapping but below the 0.80 agreement gate: no applied quad,
    // the hull is proposed for manual review.
    val w = 480
    val h = 360
    val px = paintPage(w, h, pageQuad())
    val shifted = listOf(
      EditMath.NPoint(0.36, 0.17),
      EditMath.NPoint(0.98, 0.24),
      EditMath.NPoint(0.91, 0.90),
      EditMath.NPoint(0.28, 0.82)
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(shifted, 0.9) }
    )
    assertNull("background path never applies the candidate", got.quad)
    assertNotNull(got.candidateQuad)
    assertEquals(AutoCorrect.CANDIDATE_SOURCE_HULL, got.candidateSource)
    assertEquals(0.9, got.candidateConfidence, 1e-9)
    // The hull proposal is never smaller than either quad (outer
    // bound, S6-safe: excess background, never content loss).
    assertTrue(EditMath.quadArea(got.candidateQuad!!) >= EditMath.quadArea(pageQuad()))
    assertTrue(EditMath.quadArea(got.candidateQuad!!) >= EditMath.quadArea(shifted))
  }

  @Test
  fun `far disagreement falls back to the classic candidate`() {
    // A far model quad disagrees with the classic page and no valid
    // hull covers both: the classic quad is proposed instead.
    val w = 480
    val h = 360
    val px = paintPage(w, h, pageQuad())
    val far = listOf(
      EditMath.NPoint(0.55, 0.50),
      EditMath.NPoint(0.95, 0.52),
      EditMath.NPoint(0.93, 0.95),
      EditMath.NPoint(0.55, 0.93)
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(far, 0.9) }
    )
    assertNull("background path never applies the candidate", got.quad)
    assertNotNull(got.candidateQuad)
    assertEquals(AutoCorrect.CANDIDATE_SOURCE_CLASSIC, got.candidateSource)
    assertTrue(got.candidateConfidence > 0.0)
  }

  @Test
  fun `confident rescue keeps applying, weak rescue proposes the model quad`() {
    // Blank frame: no classic quad. A confident model vote applies
    // the rescue (unchanged rescue behavior); a below-gate model quad
    // that cannot rescue still proposes the model quad for review.
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF303030.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.10, 0.10),
      EditMath.NPoint(0.90, 0.10),
      EditMath.NPoint(0.90, 0.90),
      EditMath.NPoint(0.10, 0.90)
    )
    val applied = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.85) }
    )
    assertNotNull(applied.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, applied.cornerSource)
    // A tiny model quad fails the area gate: abstain, model candidate.
    val tiny = listOf(
      EditMath.NPoint(0.40, 0.40),
      EditMath.NPoint(0.60, 0.40),
      EditMath.NPoint(0.60, 0.60),
      EditMath.NPoint(0.40, 0.60)
    )
    val abstained = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(tiny, 0.85) }
    )
    assertNull(abstained.quad)
    assertNotNull(abstained.candidateQuad)
    assertEquals(AutoCorrect.CANDIDATE_SOURCE_MODEL, abstained.candidateSource)
    assertEquals(0.85, abstained.candidateConfidence, 1e-9)
  }

  @Test
  fun `weak model vote without classic leaves no candidate`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF303030.toInt() }
    val modelQuad = listOf(
      EditMath.NPoint(0.10, 0.10),
      EditMath.NPoint(0.90, 0.10),
      EditMath.NPoint(0.90, 0.90),
      EditMath.NPoint(0.10, 0.90)
    )
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.30) }
    )
    assertNull(got.quad)
    assertNull(got.candidateQuad)
    assertNull(got.candidateSource)
    assertEquals(0.0, got.candidateConfidence, 1e-12)
  }

  @Test
  fun `no model means no candidate, byte-identical classic path`() {
    val w = 480
    val h = 360
    val px = paintPage(w, h, pageQuad())
    val got = AutoCorrect.correct(px, w, h, cornerModel = null)
    assertNull(got.candidateQuad)
    assertNull(got.candidateSource)
    assertEquals(0.0, got.candidateConfidence, 1e-12)
    assertFalse(got.cornerConsulted)
  }

  @Test
  fun `throwing model behaves as absent, with classic candidate at most`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF303030.toInt() }
    val bomb = AutoCorrect.CornerModel { _, _, _: Int ->
      throw RuntimeException("ort missing")
    }
    val got = AutoCorrect.correct(blank, w, h, cornerModel = bomb)
    assertNull(got.quad)
    // No classic quad on a blank frame and no guess: no candidate.
    assertNull(got.candidateQuad)
  }
}
