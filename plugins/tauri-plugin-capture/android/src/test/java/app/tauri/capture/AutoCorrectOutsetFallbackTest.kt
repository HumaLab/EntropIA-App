package app.tauri.capture

import app.tauri.capture.ml.NeuralSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.1.3 regression: rotation applies but the crop never does. When the
 * page fills most of the frame, the agreement hull plus the D6 safety
 * outset ([AutoCorrect.CropPolicy.hullOutsetPct], 2.4 % at L1-L3)
 * clamps to the frame and fails [AutoCorrect.acceptQuad] (area > 90 %),
 * so every crop abstains regardless of the slider level — while 0.1.0
 * applied the unexpanded hull. The fix keeps the unexpanded hull (what
 * 0.1.0 applied) when only the outset breaks the gate, instead of
 * abstaining. Same for the rescue path (raw model quad when its outset
 * breaks the gate).
 */
class AutoCorrectOutsetFallbackTest {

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

  private fun guess(
    quad: List<EditMath.NPoint>,
    confidence: Double
  ) = AutoCorrect.CornerGuess(
    quad = quad,
    confidence = confidence,
    modelId = "docquadnet-256",
    modelVersion = "a72a7cf",
    modelSha256 = "f0f2f52d"
  )

  /**
   * Production entry mirror: the slider travels as a string through
   * [NeuralSettings.parseCropLevel] into [AutoCorrect.CropPolicy.fromLevel],
   * exactly like `CapturePlugin` (`mlCropLevel` int, default 3).
   */
  private fun policyForLevel(raw: String) =
    AutoCorrect.CropPolicy.fromLevel(NeuralSettings.parseCropLevel(raw))

  private fun expand(quad: List<EditMath.NPoint>, f: Double): List<EditMath.NPoint> {
    val cx = quad.sumOf { it.x } / 4.0
    val cy = quad.sumOf { it.y } / 4.0
    return quad.map { p -> EditMath.NPoint(cx + (p.x - cx) * f, cy + (p.y - cy) * f) }
  }

  @Test
  fun `large page agreement falls back to the unexpanded hull when the outset breaks the gate`() {
    // A page nearly filling the frame: classic accepts it and the model
    // agrees, but hull + outset exceeds the 90 % cap, so the outset gate
    // fails. Production must keep the unexpanded hull (what 0.1.0
    // applied) with no outset recorded, at every slider level — instead
    // of abstaining (0.1.3: rotation applied, crop never did).
    // The model quad is the detected classic quad grown until the raw
    // hull passes the gate but +2.4 % (L1-L3) breaks it; the loop keeps
    // the fixture deterministic whatever the detected size is.
    val w = 480
    val h = 360
    val page = listOf(
      EditMath.NPoint(0.035, 0.035),
      EditMath.NPoint(0.965, 0.035),
      EditMath.NPoint(0.965, 0.965),
      EditMath.NPoint(0.035, 0.965)
    )
    val px = paintPage(w, h, page)
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull("fixture must detect the large page", classic.quad)
    val classicQuad = classic.quad!!
    var modelQuad: List<EditMath.NPoint>? = null
    var f = 1.0
    while (f <= 1.10) {
      val cand = expand(classicQuad, f)
      val rawOk = AutoCorrect.acceptQuad(CornerDetect.SuggestResult(cand, classic.confidence))
      val out = AutoCorrect.rescueQuadFor(cand, w, h, 2.4)
      val outOk = out != null &&
        AutoCorrect.acceptQuad(CornerDetect.SuggestResult(out, classic.confidence))
      if (rawOk && !outOk) {
        modelQuad = cand
        break
      }
      f += 0.005
    }
    assertNotNull("fixture needs a band where raw passes but +2.4% fails", modelQuad)
    assertTrue(
      "fixture IoU must clear the agreement gate",
      AutoCorrect.quadIoU(classicQuad, modelQuad!!) >= 0.80
    )
    for (level in listOf("1", "3")) {
      val got = AutoCorrect.correct(
        px, w, h,
        cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) },
        cropPolicy = policyForLevel(level)
      )
      assertNotNull("level $level must crop the large page, not abstain", got.quad)
      assertEquals(AutoCorrect.CORNER_SOURCE_HULL, got.cornerSource)
      assertEquals("level $level falls back with no outset", 0.0, got.cornerOutsetPct, 1e-9)
      assertTrue(got.cornerConsulted)
    }
    // L5 «Decidido» carries only 0.5 % outset: it fits the gate here, so
    // the outset quad applies — the crop applies either way, at every level.
    val decid = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) },
      cropPolicy = policyForLevel("5")
    )
    assertNotNull("level 5 must crop the large page, not abstain", decid.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, decid.cornerSource)
    assertTrue(decid.cornerConsulted)
  }

  @Test
  fun `rescue falls back to the raw model quad when its outset breaks the gate`() {
    // Classic finds nothing; the confident model quad fills ~86 % and
    // its 1 % outset exceeds the 90 % cap. Production must keep the raw
    // (clamped) model quad with no outset recorded.
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull(AutoCorrect.correct(blank, w, h).quad)
    val modelQuad = listOf(
      EditMath.NPoint(0.035, 0.035),
      EditMath.NPoint(0.965, 0.035),
      EditMath.NPoint(0.965, 0.965),
      EditMath.NPoint(0.035, 0.965)
    )
    for (level in listOf("2", "3", "5")) {
      val got = AutoCorrect.correct(
        blank, w, h,
        cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(modelQuad, 0.9) },
        cropPolicy = policyForLevel(level)
      )
      assertNotNull("level $level must rescue the large page, not abstain", got.quad)
      assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
      assertEquals("level $level falls back with no outset", 0.0, got.cornerOutsetPct, 1e-9)
    }
  }

  @Test
  fun `field geometry keeps the hull when the outset fits the gate`() {
    // Control: the standard fixture hull + 2 % outset still fits, so the
    // outset quad applies with its outset recorded (no fallback).
    val w = 480
    val h = 360
    val page = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val px = paintPage(w, h, page)
    val classic = AutoCorrect.correct(px, w, h)
    assertNotNull(classic.quad)
    val wide = AutoCorrect.CropPolicy(
      agreementIou = 0.80, modelMinConf = 0.50,
      highAgreementIou = 0.90, rescueThreshold = 0.80, rescueOutsetPct = 1.0,
      hullOutsetPct = 2.0
    )
    val got = AutoCorrect.correct(
      px, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(classic.quad!!, 0.9) },
      cropPolicy = wide
    )
    assertNotNull(got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_HULL, got.cornerSource)
    assertEquals(2.0, got.cornerOutsetPct, 1e-9)
  }
}
