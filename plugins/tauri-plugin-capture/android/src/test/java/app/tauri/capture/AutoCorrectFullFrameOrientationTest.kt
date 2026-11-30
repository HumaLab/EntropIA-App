package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5c/T9 S5-S6 (D5, D6): full-frame rotation-only fallback.
 *
 * When no quad is applied (classic finds none, or the corner agreement
 * abstains), the orientation is still evaluated on the whole
 * (downscaled, unwarped) frame and a rotation-only correction applies
 * (no crop, no trims, no skew) under the SAME agreement policy as the
 * page path (classic on the full frame agrees with the neural vote, or
 * classic abstains and neural >= 0.90; any disagreement -> no rotation).
 *
 * Provenance: processing.orientation carries scope "full-frame" and
 * processing.corners stays source "none". Classic mode with no model
 * stays byte-identical to today (no full-frame rotation without a
 * neural vote).
 */
class AutoCorrectFullFrameOrientationTest {

  /** Full-frame text with NO page borders: white fills the frame, so
   * PaperRegion/CornerDetect find no quad (100% area, touches borders),
   * but PageOrientation sees the bars. Upright bars -> classic upright. */
  private fun fullFrameUprightText(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (r in 0 until 12) {
      val by = 12 + r * ((h - 24) / 12)
      for (x in 10 until w - 10) {
        for (dy in 0 until 5) px[(by + dy) * w + x] = 0xFF000000.toInt()
        if ((x - 10) % 17 < 3) {
          for (dy in 6 until 15) {
            val y = by - dy
            if (y in 0 until h) px[y * w + x] = 0xFF000000.toInt()
          }
        }
      }
    }
    return Triple(px, w, h)
  }

  /** Same, but vertical bars with ticks protruding left, so the classic
   * full-frame vote pronounces a sideways rotation (non-zero). */
  private fun fullFrameSidewaysText(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (c in 0 until 12) {
      val bx = 12 + c * ((w - 24) / 12)
      for (y in 10 until h - 10) {
        for (dx in 0 until 5) px[y * w + bx + dx] = 0xFF000000.toInt()
        if ((y - 10) % 17 < 3) {
          for (dx in 6 until 15) {
            val x = bx - dx
            if (x in 0 until w) px[y * w + x] = 0xFF000000.toInt()
          }
        }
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

  @Test
  fun `no quad without a model stays byte-identical with no rotation`() {
    val (px, w, h) = fullFrameSidewaysText()
    val classic = AutoCorrect.correct(px, w, h)
    // Fixture check: no quad on a borderless full-frame text image.
    assertNull("fixture must yield no quad, got ${classic.quad}", classic.quad)
    assertEquals(0, classic.rotationDegrees)
    val withNull = AutoCorrect.correct(px, w, h, orientationModel = null, cornerModel = null)
    assertEquals(classic, withNull)
    assertFalse(withNull.orientationNeuralConsulted)
    assertNull(withNull.orientationScope)
  }

  @Test
  fun `full-frame agreement applies a rotation-only correction`() {
    val (px, w, h) = fullFrameSidewaysText()
    val classic = AutoCorrect.correct(px, w, h)
    assertNull(classic.quad)
    // What the classic full-frame vote says (for the agreement).
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(
      "sideways full-frame fixture must make classic pronounce, got ${fullClassic.rotationDegrees}/${fullClassic.reason}",
      fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright"
    )
    val neuralRot = fullClassic.rotationDegrees
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(neuralRot, 0.95f) }
    )
    // Rotation-only: quad null, no trims, no skew, but the agreed rotation.
    assertNull(got.quad)
    assertEquals(neuralRot, got.rotationDegrees)
    assertTrue(got.trim.isZero())
    assertTrue(got.appliedTrim.isZero())
    assertEquals(0.0, got.straightenDegrees, 0.0)
    // Provenance: neural won on the full frame; corners stayed none.
    assertEquals("neural", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
    assertEquals("none", got.cornerSource)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `full-frame disagreement plus confident neural applies neural-alone (T21)`() {
    // T21 S5-S6 (L35 pre-registered rule): on the full frame, a
    // confident disagreeing vote (>= 0.85) overrides the veto. Below
    // 0.85 the original is preserved (S6).
    val (px, w, h) = fullFrameSidewaysText()
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright")
    val disagree = (fullClassic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.95f) }
    )
    assertNull(got.quad)
    assertEquals(disagree, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SOURCE_NEURAL_ALONE, got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
    assertEquals("none", got.cornerSource)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `full-frame abstain plus confident neural applies the neural vote`() {
    // Blank full frame: classic abstains (low-ink), confident neural wins.
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val classic = AutoCorrect.correct(blank, w, h)
    assertNull(classic.quad)
    assertEquals(0, classic.rotationDegrees)
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.95f) }
    )
    assertNull(got.quad)
    assertEquals(180, got.rotationDegrees)
    assertEquals("neural", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
    assertEquals("none", got.cornerSource)
    assertTrue(got.trim.isZero())
    assertEquals(0.0, got.straightenDegrees, 0.0)
  }

  @Test
  fun `full-frame abstain plus weak neural preserves the original`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.50f) }
    )
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `full-frame agreement below 0_85 preserves the original`() {
    // T5c/T9 A S6 hardening: a weak agreeing vote (o58: 0.51-0.83)
    // must not rotate the full frame, even when classic agrees.
    val (px, w, h) = fullFrameSidewaysText()
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(
      "sideways full-frame must pronounce for the 0.85 gate test, got ${fullClassic.rotationDegrees}/${fullClassic.reason}",
      fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright"
    )
    val neuralRot = fullClassic.rotationDegrees
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(neuralRot, 0.84f) }
    )
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
  }

  @Test
  fun `corner abstain still evaluates full-frame orientation`() {
    // Classic finds no quad; the corner model votes LOW (below the T9
    // rescue gate 0.80), so corners abstain, yet the full-frame
    // orientation agreement still applies a rotation. A confident DQ
    // (>= 0.80) would now rescue (see AutoCorrectCornerModelTest) and
    // take the page path instead of this fallback.
    val (px, w, h) = fullFrameSidewaysText()
    val fullClassic = PageOrientation.estimate(px, w, h)
    val neuralRot = fullClassic.rotationDegrees
    val cornerGuess = AutoCorrect.CornerGuess(
      quad = listOf(
        EditMath.NPoint(0.1, 0.1),
        EditMath.NPoint(0.9, 0.1),
        EditMath.NPoint(0.9, 0.9),
        EditMath.NPoint(0.1, 0.9)
      ),
      confidence = 0.30,
      modelId = "docquadnet-256",
      modelVersion = "a72a7cf",
      modelSha256 = "f0f2"
    )
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(neuralRot, 0.95f) },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> cornerGuess }
    )
    // Corners abstained (no classic quad to agree with)...
    assertEquals("none", got.cornerSource)
    assertTrue(got.cornerConsulted)
    // ...but the rotation-only correction still applied.
    assertNull(got.quad)
    assertEquals(neuralRot, got.rotationDegrees)
    assertEquals("full-frame", got.orientationScope)
  }
}
