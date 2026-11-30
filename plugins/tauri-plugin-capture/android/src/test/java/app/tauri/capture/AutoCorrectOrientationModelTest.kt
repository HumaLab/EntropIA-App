package app.tauri.capture

import org.junit.Assert.assertFalse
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

  /** White page bearing horizontal text-like bars with ascender ticks:
   * the classic pipeline pronounces "upright" (rotation 0) on it. */
  private fun uprightTextPage(w: Int = 480, h: Int = 360): Triple<IntArray, Int, Int> {
    val px = IntArray(w * h) { 0xFF202020.toInt() }
    val x0 = (w * 0.10).toInt()
    val x1 = (w * 0.90).toInt()
    val y0 = (h * 0.10).toInt()
    val y1 = (h * 0.90).toInt()
    for (y in y0 until y1) for (x in x0 until x1) px[y * w + x] = 0xFFFFFFFF.toInt()
    // Twelve text rows: a solid bar plus ascender ticks protruding up.
    for (r in 0 until 12) {
      val by = y0 + 12 + r * ((y1 - y0 - 24) / 12)
      for (x in x0 + 10 until x1 - 10) {
        for (dy in 0 until 5) px[(by + dy) * w + x] = 0xFF000000.toInt()
        if ((x - x0) % 17 < 3) {
          for (dy in 6 until 15) px[(by - dy) * w + x] = 0xFF000000.toInt()
        }
      }
    }
    return Triple(px, w, h)
  }

  /** Same page rotated: vertical bars with ticks protruding left, so the
   * classic pipeline pronounces a sideways (non-zero) rotation. */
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
    // Same decision as the model-less call, but the consultation happened.
    assertEquals(expected.copy(orientationNeuralConsulted = true), got)
    assertTrue(got.orientationSource == "classic" || got.orientationSource == "none")
    assertTrue(got.orientationNeuralConsulted)
    assertNull(got.orientationNeuralProbability)
  }

  @Test
  fun `throwing model never escapes and behaves like no model`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val bomb = AutoCorrect.OrientationModel { _, _, _ -> throw RuntimeException("ort missing") }
    assertEquals(
      expected.copy(orientationNeuralConsulted = true),
      AutoCorrect.correct(px, w, h, orientationModel = bomb)
    )
  }

  @Test
  fun `model failing with an Error never escapes and behaves like no model`() {
    val (px, w, h) = pageWithQuad()
    val expected = AutoCorrect.correct(px, w, h)
    val missing = AutoCorrect.OrientationModel { _, _, _ -> throw NoClassDefFoundError("ai/onnxruntime/OrtEnvironment") }
    assertEquals(
      expected.copy(orientationNeuralConsulted = true),
      AutoCorrect.correct(px, w, h, orientationModel = missing)
    )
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
    // Same decision; the losing vote is still recorded (D8).
    assertEquals(
      expected.copy(
        orientationNeuralConsulted = true,
        orientationNeuralRotation = 180,
        orientationNeuralProbability = 0.05f.toDouble()
      ),
      got
    )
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
    assertEquals(
      expected.copy(
        orientationNeuralConsulted = true,
        orientationNeuralRotation = 45,
        orientationNeuralProbability = 0.99f.toDouble()
      ),
      got
    )
    assertTrue(got.orientationSource == "classic" || got.orientationSource == "none")
  }

  @Test
  fun `agreement threshold is 0_90`() {
    // T8 S5: the abstain-branch gate of the agreement policy.
    assertEquals(0.90f, AutoCorrect.ORIENTATION_NEURAL_THRESHOLD)
  }

  @Test
  fun `disagreeing confident neural applies neural-alone (T21)`() {
    // T21 S5-S6 (L35 pre-registered rule): a confident neural vote
    // (>= 0.85) overrides even a pronounced classic disagreement —
    // the vote is taken on the same page warp. Below 0.85 the veto
    // stands (see the weak/mid disagreeing tests).
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(
      "sideways fixture must make classic pronounce, got ${classic.rotationDegrees}/${classic.orientationReason}",
      classic.rotationDegrees != 0
    )
    val disagree = (classic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.95f) }
    )
    assertEquals(disagree, got.rotationDegrees)
    assertEquals(AutoCorrect.ORIENTATION_SOURCE_NEURAL_ALONE, got.orientationSource)
    assertNull(got.orientationScope)
    // The consultation is still recorded (D8).
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(0.95, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `disagreeing weak neural preserves the original`() {
    // R3-001 (S6): the disagreement veto is probability-independent —
    // a weak 0.05 vote still discards the pronounced classic rotation.
    // The baseline (no model) would have applied the classic rotation.
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(
      "sideways fixture must make classic pronounce, got ${classic.rotationDegrees}/${classic.orientationReason}",
      classic.rotationDegrees != 0
    )
    val disagree = (classic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.05f) }
    )
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertNull(got.orientationModelId)
    // The consulted vote is recorded (D8).
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(disagree, got.orientationNeuralRotation)
    assertEquals(0.05, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `disagreeing mid neural preserves the original`() {
    // R3-001 (S6): same veto at a mid 0.50 vote — below the abstain
    // threshold, yet still blocking the classic rotation on conflict.
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(
      "sideways fixture must make classic pronounce, got ${classic.rotationDegrees}/${classic.orientationReason}",
      classic.rotationDegrees != 0
    )
    val disagree = (classic.rotationDegrees + 180) % 360
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(disagree, 0.50f) }
    )
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertNull(got.orientationModelId)
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(disagree, got.orientationNeuralRotation)
    assertEquals(0.50, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `agreeing neural applies the common rotation with neural provenance`() {
    val (px, w, h) = sidewaysTextPage()
    val classic = AutoCorrect.correct(px, w, h)
    assertTrue(
      "sideways fixture must make classic pronounce, got ${classic.rotationDegrees}/${classic.orientationReason}",
      classic.rotationDegrees != 0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ ->
        guess(classic.rotationDegrees, 0.95f)
      }
    )
    assertEquals(classic.rotationDegrees, got.rotationDegrees)
    assertEquals("neural", got.orientationSource)
    assertEquals("pp-lcnet-doc-ori", got.orientationModelId)
    assertEquals(0.95, got.orientationProbability, 1e-6)
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(0.95, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `classic abstention plus confident neural applies the neural vote`() {
    // Blank page: no text, the classic pipeline abstains.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertEquals(0, classic.rotationDegrees)
    assertTrue(classic.orientationReason != "upright")
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(90, 0.95f) }
    )
    assertEquals(90, got.rotationDegrees)
    assertEquals("neural", got.orientationSource)
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(0.95, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `classic abstention plus weak neural preserves the original`() {
    // Below ORIENTATION_NEURAL_THRESHOLD the lone neural vote is not
    // evidence: neural-first at 0.30 would apply it.
    val (px, w, h) = pageWithQuad()
    val classic = AutoCorrect.correct(px, w, h)
    assertEquals(0, classic.rotationDegrees)
    assertTrue(classic.orientationReason != "upright")
    val got = AutoCorrect.correct(
      px, w, h,
      orientationModel = AutoCorrect.OrientationModel { _, _, _ -> guess(90, 0.50f) }
    )
    assertEquals(0, got.rotationDegrees)
    assertEquals("none", got.orientationSource)
    assertNull(got.orientationModelId)
    // Consulted but outvoted by the threshold: probability recorded.
    assertTrue(got.orientationNeuralConsulted)
    assertEquals(0.50, got.orientationNeuralProbability!!, 1e-6)
  }

  @Test
  fun `unconsulted result records no neural provenance`() {
    val (px, w, h) = pageWithQuad()
    val got = AutoCorrect.correct(px, w, h)
    assertFalse(got.orientationNeuralConsulted)
    assertNull(got.orientationNeuralProbability)
    val summary = AutoCorrect.describe(got)
    assertTrue(summary, summary.contains("orientationNeuralConsulted=false"))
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
