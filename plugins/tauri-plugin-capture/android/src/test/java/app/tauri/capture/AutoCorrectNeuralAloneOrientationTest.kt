package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T21 S5-S6 (L35 pre-registered rule): when the 0.1.10 orientation
 * policy abstains (no agreement-based rotation), the PP-LCNet doc-ori
 * vote alone applies if its probability reaches 0.85. The vote is
 * taken on the same input the 0.1.10 policy uses for that photo (page
 * warp / DQ crop / full frame per the existing scopes).
 *
 * The threshold (0.85) was fixed on AGN 1918 BEFORE looking at AGN
 * 1917 and must not be tuned on AGN 1917: [neural-alone threshold is
 * 0_85] pins it. Provenance records the new decision path as
 * `orientationSource=neural-alone` (distinct from agreement `neural`),
 * with the scope of the input that produced it. Classic/no-model
 * paths stay byte-identical (null model == default call).
 *
 * Fixtures are synthetic; never user photos.
 */
class AutoCorrectNeuralAloneOrientationTest {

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

  /** White page with no text: classic finds a quad but abstains on orientation. */
  private fun blankPage(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFF202020.toInt() }
    val x0 = (w * 0.10).toInt()
    val x1 = (w * 0.90).toInt()
    val y0 = (h * 0.10).toInt()
    val y1 = (h * 0.90).toInt()
    for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = 0xFFFFFFFF.toInt()
    return Triple(px, w, h)
  }

  /** Same page with sideways text: the classic page path pronounces. */
  private fun sidewaysTextPage(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFF202020.toInt() }
    val x0 = (w * 0.10).toInt()
    val x1 = (w * 0.90).toInt()
    val y0 = (h * 0.10).toInt()
    val y1 = (h * 0.90).toInt()
    for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = 0xFFFFFFFF.toInt()
    for (c in 0 until 12) {
      val bx = x0 + 12 + c * ((x1 - x0 - 24) / 12)
      for (y in y0 + 10 until y1 - 10) {
        for (dx in 0 until 5) px[y * w + bx + dx] = 0xFF000000.toInt()
        if ((y - y0) % 17 < 3) {
          for (dx in 6 until 15) px[y * w + bx - dx] = 0xFF000000.toInt()
        }
      }
    }
    return Triple(px, w, h)
  }

  /** Borderless sideways text: no quad, the classic full-frame vote pronounces. */
  private fun sidewaysFullFrame(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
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

  @Test
  fun `neural-alone threshold is 0_85`() {
    assertEquals(0.85f, AutoCorrect.ORIENTATION_NEURAL_ALONE_THRESHOLD)
  }

  @Test
  fun `page abstain plus 0_87 applies neural-alone`() {
    val (px, w, h) = blankPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertEquals(0, classic.rotationDegrees)
    assertTrue(classic.orientationReason != "upright")
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(90, 0.87f) }
    )
    assertEquals(90, got.rotationDegrees)
    assertEquals("neural-alone", got.orientationSource)
    assertNull(got.orientationScope)
    assertEquals("pp-lcnet-doc-ori", got.orientationModelId)
    assertEquals(0.87, got.orientationProbability, 1e-6)
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(90, got.orientationNeuralRotation)
  }

  @Test
  fun `page abstain plus 0_84 preserves the original`() {
    val (px, w, h) = blankPage()
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(90, 0.84f) }
    )
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `page disagreement plus 0_87 overrides the veto with neural-alone`() {
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(
      "sideways fixture must make classic pronounce, got ${classic.rotationDegrees}/${classic.orientationReason}",
      classic.rotationDegrees != 0
    )
    val disagree = (classic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.87f) }
    )
    assertEquals(disagree, got.rotationDegrees)
    assertEquals("neural-alone", got.orientationSource)
    assertNull(got.orientationScope)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `page disagreement plus 0_84 still vetoes`() {
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(classic.rotationDegrees != 0)
    val disagree = (classic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.84f) }
    )
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `full-frame abstain plus 0_87 applies neural-alone`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val classic = AutoCorrect.correct(blank, w, h)
    assertNull(classic.quad)
    assertEquals(0, classic.rotationDegrees)
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.87f) }
    )
    assertNull(got.quad)
    assertEquals(180, got.rotationDegrees)
    assertEquals("neural-alone", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `full-frame abstain plus 0_84 preserves the original`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.84f) }
    )
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
  }

  @Test
  fun `full-frame disagreement plus 0_87 applies neural-alone`() {
    val (px, w, h) = sidewaysFullFrame()
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright")
    val disagree = (fullClassic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.87f) }
    )
    assertNull(got.quad)
    assertEquals(disagree, got.rotationDegrees)
    assertEquals("neural-alone", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
  }

  @Test
  fun `full-frame disagreement plus 0_84 preserves the original`() {
    val (px, w, h) = sidewaysFullFrame()
    val fullClassic = PageOrientation.estimate(px, w, h)
    assertTrue(fullClassic.rotationDegrees != 0 || fullClassic.reason == "upright")
    val disagree = (fullClassic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.84f) }
    )
    assertNull(got.quad)
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertEquals("full-frame", got.orientationScope)
  }

  @Test
  fun `dq-crop abstain-alone 0_87 applies neural-alone on the dq scope`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, ow, oh ->
        // DQ warp is smaller than the full frame; full-frame abstains.
        if (ow == w && oh == h) guess(0, 0.40f) else guess(270, 0.87f)
      },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.60) }
    )
    assertNull(got.quad)
    assertEquals(270, got.rotationDegrees)
    assertEquals("neural-alone", got.orientationSource)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_DQ_CROP, got.orientationScope)
    assertTrue(got.orientationNeuralConsulted)
  }

  @Test
  fun `dq-crop 0_84 falls through to the full frame`() {
    val w = 480
    val h = 360
    val blank = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val got = AutoCorrect.correct(
      blank, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, ow, oh ->
        if (ow == w && oh == h) guess(180, 0.95f) else guess(180, 0.84f)
      },
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> dqQuad(0.60) }
    )
    assertNull(got.quad)
    assertEquals(180, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SCOPE_FULL_FRAME, got.orientationScope)
  }

  @Test
  fun `null model stays byte-identical on the new fixtures`() {
    val (px, w, h) = blankPage()
    assertEquals(
      AutoCorrect.correct(px, w, h),
      AutoCorrect.correct(px, w, h, orientationModel = null)
    )
    val (fx, fw, fh) = sidewaysFullFrame()
    assertEquals(
      AutoCorrect.correct(fx, fw, fh),
      AutoCorrect.correct(fx, fw, fh, orientationModel = null)
    )
  }
}
