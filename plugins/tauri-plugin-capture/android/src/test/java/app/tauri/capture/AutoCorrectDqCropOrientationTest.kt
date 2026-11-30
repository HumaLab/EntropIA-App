package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T20 S5-S6: DQ-crop orientation fallback.
 *
 * When no quad applies (classic finds none or the corner agreement
 * abstains) but a corner model returned a geometrically valid quad with
 * confidence at or above the policy model floor, the orientation votes
 * on the DQ-crop warp (the model quad warped at full detail) BEFORE the
 * full-frame fallback. The DQ crop isolates the page (less desk
 * clutter), so the neural vote is page-like (strong) instead of
 * full-frame-weak (0.49-0.86 on AGN 1918 sideways spreads).
 *
 * Policy (S6-safe, additive): the DQ warp uses the SAME agreement
 * policy as the page path (agree any-prob, abstain-alone >= 0.90, any
 * disagreement preserves). When the DQ vote yields a rotation it
 * applies rotation-only (no quad, no trims) with scope "dq-crop";
 * otherwise the existing full-frame fallback runs unchanged, so all
 * previous full-frame tests stay green.
 *
 * Fixtures are synthetic; never user photos.
 */
class AutoCorrectDqCropOrientationTest {

  private fun guess(rotationToApply: Int, probability: Float) =
    AutoCorrect.OrientationGuess(
      rotationToApply = rotationToApply,
      probability = probability,
      probs = floatArrayOf(0.1f, 0.1f, 0.1f, 0.7f),
      modelId = "pp-lcnet-doc-ori",
      modelVersion = "7330ab7",
      modelSha256 = "abc"
    )

  private fun dqQuad(conf: Double = 0.60) = AutoCorrect.CornerGuess(
    quad = listOf(
      EditMath.NPoint(0.1, 0.1),
      EditMath.NPoint(0.9, 0.1),
      EditMath.NPoint(0.9, 0.9),
      EditMath.NPoint(0.1, 0.9)
    ),
    confidence = conf,
    modelId = "docquadnet-256",
    modelVersion = "3af429a",
    modelSha256 = "ec00"
  )

  /** Blank frame: classic finds no quad (full-frame area), classic
   * orientation abstains (low-ink), so the DQ crop decides. */
  @Test
  fun `dq-crop applies when full-frame would also apply but dq is tried first`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    // Sanity: no quad, classic abstains.
    val classic = AutoCorrect.correct(blank, w, h)
    assertNull(classic.quad)
    assertEquals(0, classic.rotationDegrees)
    // Both DQ-crop and full-frame see the same stub vote here (the
    // fake ignores input); the scope proves the DQ path ran first.
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(270, 0.95f) },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.60) }
    )
    assertNull(got.quad)
    assertEquals(270, got.rotationDegrees)
    assertEquals("neural", got.orientationSource)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_DQ_CROP, got.orientationScope)
    assertEquals("none", got.cornerSource)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `dq-crop below the model floor falls back to full-frame`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    // DQ 0.30 < model floor 0.50: DQ crop is skipped, full-frame applies.
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.95f) },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.30) }
    )
    assertNull(got.quad)
    assertEquals(180, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_FULL_FRAME, got.orientationScope)
  }

  @Test
  fun `dq-crop disagreement falls back to full-frame`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    // The fake sees every warp: return disagreement on the DQ warp
    // (classic abstains there, neural weak) but agreement on the full
    // frame. Implemented by input size: the DQ warp of a 0.1-0.9 quad
    // is smaller than the full frame in at least one dimension.
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { argb, ow, oh ->
        // Full frame is exactly w x h; any warp is smaller.
        if (ow == w && oh == h) guess(180, 0.95f) else guess(90, 0.50f)
      },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.60) }
    )
    assertNull(got.quad)
    // DQ crop abstained (0.50 < 0.90 on classic abstain); full-frame won.
    assertEquals(180, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_FULL_FRAME, got.orientationScope)
  }

  /**
   * T20 S6: a weak DQ agreement (correlated classic+neural failure,
   * e.g. AGN 1918 Foto00167 at 0.54) must not rotate. The DQ path
   * hardens agreement to 0.85 (same as the full frame); below it the
   * full-frame vote still runs.
   */
  @Test
  fun `dq-crop weak agreement falls back to full-frame`() {
    val w = 480
    val h = 360
    // Borderless sideways text: no classic quad, DQ warp still text.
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
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(
      "sideways fixture must pronounce, got ${fullClassic.rotationDegrees}/${fullClassic.reason}",
      fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright"
    )
    val neuralRot = fullClassic.rotationDegrees
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { argb, ow, oh ->
        // DQ warp is smaller than the full frame; agree weakly there,
        // strongly on the full frame.
        if (ow == w && oh == h) guess(neuralRot, 0.95f) else guess(neuralRot, 0.60f)
      },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.60) }
    )
    assertNull(got.quad)
    // 0.60 < 0.85: DQ agreement blocked, full-frame won.
    assertEquals(neuralRot, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_FULL_FRAME, got.orientationScope)
  }
}
