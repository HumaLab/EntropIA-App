package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 S5/S6 (D5, D7, D8): hybrid neural/classic orientation in
 * [AutoCorrect.correct].
 *
 * Policy (conservative): a confident neural guess (probability >=
 * [AutoCorrect.ORIENTATION_NEURAL_THRESHOLD]) wins (source "neural");
 * otherwise the classic pipeline decides exactly as today (source
 * "classic" when it pronounces, "none" when rotation stays 0 without a
 * confident classic vote). Corners/quad logic is untouched (D6).
 *
 * Compatibility: with `orientationModel == null` the decision fields
 * must be identical to the model-less call, so the existing
 * [AutoCorrectTest]/[AutoCorrectR9bTest] suites (unchanged) prove no
 * regression; [null model equals the default call] pins it directly.
 */
class AutoCorrectOrientationModelTest {

  private fun pageWithQuad(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFF202020.toInt() }
    val x0 = (w * 0.10).toInt()
    val x1 = (w * 0.90).toInt()
    val y0 = (h * 0.10).toInt()
    val y1 = (h * 0.90).toInt()
    for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = 0xFFFFFFFF.toInt()
    return Triple(px, w, h)
  }

  private fun guess(
    rotationToApply: Int,
    probability: Float
  ) = AutoCorrect.OrientationGuess(
    rotationToApply = rotationToApply,
    probability = probability,
    probs = floatArrayOf(0.1f, 0.1f, 0.1f, 0.7f),
    modelId = "pp-lcnet-doc-ori",
    modelVersion = "7330ab7",
    modelSha256 = "abc"
  )

  @Test
  fun `null model equals the default call`() {
    val (px, w, h) = pageWithQuad()
    val a = AutoCorrect.correct(px, w, h)
    val b = AutoCorrect.correct(px, w, h, orientationModel = null)
    assertEquals(a, b)
    // Null model never reports a neural source.
    assertTrue(b.orientationSource == "classic" || b.orientationSource == "none")
    assertNull(b.orientationModelId)
  }

  @Test
  fun `null model equals the default call on blank input too`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertEquals(
      AutoCorrect.correct(blank, w, h),
      AutoCorrect.correct(blank, w, h, orientationModel = null)
    )
  }

  @Test
  fun `model returning null behaves like no model`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(px, w, h, orientationModel = AutoCorrect.OrientationModel { _, _, _ -> null })
    assertEquals(expected, got)
    assertTrue(got.orientationSource == "classic" || got.orientationSource == "none")
  }

  @Test
  fun `throwing model never escapes and behaves like no model`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val bomb = AutoCorrect.OrientationModel { _, _, _ -> throw RuntimeException("ort missing") }
    assertEquals(expected, AutoCorrect.correct(px, w, h, orientationModel = bomb))
  }

  @Test
  fun `model failing with an Error never escapes and behaves like no model`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val missing = AutoCorrect.OrientationModel { _, _, _ -> throw NoClassDefFoundError("ai/onnxruntime/OrtEnvironment") }
    assertEquals(expected, AutoCorrect.correct(px, w, h, orientationModel = missing))
  }

  @Test
  fun `confident neural guess overrides the rotation with provenance`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    val neural = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(90, 0.95f) }
    )
    assertEquals(90, neural.rotationDegrees)
    assertEquals("neural", neural.orientationSource)
    assertEquals("pp-lcnet-doc-ori", neural.orientationModelId)
    assertEquals("7330ab7", neural.orientationModelVersion)
    assertEquals("abc", neural.orientationModelSha256)
    assertEquals(0.95, neural.orientationProbability, 1e-6)
    // The quad/trim/skew decision is the classic one; only the rotation
    // (and its provenance) changes.
    assertEquals(classic.quad, neural.quad)
    assertEquals(classic.trim, neural.trim)
    if (classic.rotationDegrees != 90) assertNotEquals(classic.rotationDegrees, neural.rotationDegrees)
    val summary = AutoCorrect.describe(neural)
    assertTrue(summary, summary.contains("orientationSource=neural"))
    assertTrue(summary, summary.contains("orientationModelId=pp-lcnet-doc-ori"))
    assertTrue(summary, summary.contains("rotation=90"))
  }

  @Test
  fun `weak neural guess falls back to the classic decision`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(180, 0.05f) }
    )
    assertEquals(expected, got)
    assertTrue(got.orientationSource == "classic" || got.orientationSource == "none")
    assertNull(got.orientationModelId)
  }

  @Test
  fun `invalid neural rotation is ignored`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(45, 0.99f) }
    )
    assertEquals(expected, got)
    assertTrue(got.orientationSource == "classic" || got.orientationSource == "none")
  }

  @Test
  fun `describe reports provenance for every source`() {
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.describe(AutoCorrect.correct(px, w, h))
    assertTrue(classic, classic.contains("orientationSource="))
    assertTrue(classic, classic.contains("orientationProbability="))
    val neural = AutoCorrect.describe(
      AutoCorrect.correct(
        px, w, h,
        orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(270, 0.9f) }
      )
    )
    assertTrue(neural, neural.contains("orientationSource=neural"))
  }
}
