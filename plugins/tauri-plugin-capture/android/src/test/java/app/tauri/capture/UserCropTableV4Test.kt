package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T27 S5/S6/S7/S8: the user-defined «Recorte automático» table for v4
 * (L49 verbatim: `1 = 75% 2,5%; 2 = 65% 2,0%; 3 = 62% 0,5%
 * (posición por defecto); 4 = 59% 0,1%; 5 = 50% -0,5%`). Follow-up
 * user decision: L5 keeps the 0.50 rescue threshold but the margin is
 * 0,0 % (no inset into the page) for BOTH outsets; L1-L4 unchanged.
 * Follow-up user decision («cambia 59% por 61% y 50% por 60%»): L4
 * rescue 0.61, L5 rescue 0.60 (== the accept floor: no masking gap);
 *
 * The percent is the model-rescue confidence threshold of v4; the
 * margin (outset, percent) applies to BOTH the hull/agreement outset
 * and the rescue outset of that level. A negative margin insets the
 * crop INTO the page: the outset geometry must handle the sign
 * (inset toward the centroid, quad still valid/convex/inside the
 * frame; collapse insets to null so the policy abstains instead of
 * applying an inverted quad). Every other v4 gate stays unchanged
 * (classic min, model floor, agreement IoU, containment 0.45, accept
 * floor); legacy and v3 tables stay byte-identical; default level
 * stays 3.
 */
class UserCropTableV4Test {

  private val userVersion = AutoCorrect.CORNER_MODEL_V4_VERSION

  private fun insetQuad(): List<EditMath.NPoint> = listOf(
    EditMath.NPoint(0.25, 0.25),
    EditMath.NPoint(0.75, 0.25),
    EditMath.NPoint(0.75, 0.75),
    EditMath.NPoint(0.25, 0.75)
  )

  private fun guess(quad: List<EditMath.NPoint>, confidence: Double) =
    AutoCorrect.CornerGuess(
      quad = quad,
      confidence = confidence,
      modelId = "docquadnet-256",
      modelVersion = userVersion,
      modelSha256 = "700b533e"
    )

  @Test
  fun `user table carries exactly the user-decided rescue thresholds`() {
    val expected = listOf(0.75, 0.65, 0.62, 0.61, 0.60)
    val table = AutoCorrect.CropPolicy.PRESETS_V4_USER
    assertEquals(5, table.size)
    for (level in 1..5) {
      val p = table[level - 1]
      assertNotNull("L$level rescue must be on (L1 enabled at 0.75)", p.rescueThreshold)
      assertEquals("L$level rescue", expected[level - 1], p.rescueThreshold!!, 1e-9)
    }
  }

  @Test
  fun `user table applies the margin to both hull and rescue outsets`() {
    // Follow-up decision: L5 margin 0.0 % (no inset); L1-L4 unchanged.
    val expected = listOf(2.5, 2.0, 0.5, 0.1, 0.0)
    val table = AutoCorrect.CropPolicy.PRESETS_V4_USER
    for (level in 1..5) {
      val p = table[level - 1]
      assertEquals("L$level rescue outset", expected[level - 1], p.rescueOutsetPct, 1e-9)
      assertEquals("L$level hull outset", expected[level - 1], p.hullOutsetPct, 1e-9)
    }
  }

  @Test
  fun `user table keeps every other v4 gate unchanged`() {
    val table = AutoCorrect.CropPolicy.PRESETS_V4_USER
    val hi = listOf(null, 0.93, 0.90, 0.88, 0.88)
    for (level in 1..5) {
      val p = table[level - 1]
      val shipped = AutoCorrect.CropPolicy.PRESETS_V4[level - 1]
      assertEquals("L$level agreement", shipped.agreementIou, p.agreementIou, 1e-9)
      assertEquals("L$level model floor", shipped.modelMinConf, p.modelMinConf, 1e-9)
      if (hi[level - 1] == null) {
        assertNull("L$level HI stays off", p.highAgreementIou)
      } else {
        assertEquals("L$level HI", hi[level - 1]!!, p.highAgreementIou!!, 1e-9)
      }
      if (level == 1) {
        assertNull("L1 containment stays off", p.containmentThreshold)
      } else {
        assertEquals("L$level containment", 0.45, p.containmentThreshold!!, 1e-9)
      }
    }
    assertEquals("default level stays 3", 3, AutoCorrect.CropPolicy.DEFAULT_LEVEL)
  }

  @Test
  fun `v4 selection serves the user table with its own provenance id`() {
    assertTrue(
      "cb76c2f selects the user table",
      AutoCorrect.CropPolicy.presetsFor(userVersion) === AutoCorrect.CropPolicy.PRESETS_V4_USER
    )
    assertEquals("v4-user-v1", AutoCorrect.tableIdFor(userVersion))
    assertEquals("v4-user-v1", AutoCorrect.CROP_TABLE_V4_USER_ID)
    // The shipped v4 table keeps its provenance id for the measurement
    // (the probe references PRESETS_V4 directly); selection by version
    // now serves the user table.
    assertEquals("v4-v1", AutoCorrect.CROP_TABLE_V4_ID)
    // The shipped tables stay reachable and unchanged.
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("3af429a") === AutoCorrect.CropPolicy.PRESETS_V3
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("a72a7cf") === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor(null) === AutoCorrect.CropPolicy.PRESETS
    )
    assertEquals("v3-v1", AutoCorrect.tableIdFor("3af429a"))
    assertEquals("legacy-v1", AutoCorrect.tableIdFor(null))
  }

  @Test
  fun `shipped v4 table keeps the exact T24 evaluated gates`() {
    // Regression pin: T27 adds a table, it must not move the shipped one.
    val table = AutoCorrect.CropPolicy.PRESETS_V4
    assertNull(table[0].rescueThreshold)
    for (i in 1..4) {
      assertEquals(0.62, table[i].rescueThreshold!!, 1e-9)
      assertEquals(2.0, table[i].rescueOutsetPct, 1e-9)
    }
    assertEquals(1.5, table[3].hullOutsetPct, 1e-9)
    assertEquals(0.5, table[4].hullOutsetPct, 1e-9)
  }

  @Test
  fun `negative outset insets into the page and stays valid`() {
    val w = 400
    val h = 300
    val quad = insetQuad()
    val inset = AutoCorrect.rescueQuadFor(quad, w, h, -0.5)
    assertNotNull("a -0.5 % inset must stay a usable quad", inset)
    assertTrue(EditMath.isValidQuad(inset!!))
    // Strictly inside the original on every side (into the page):
    // TL moves down-right, TR down-left, BR up-left, BL up-right.
    assertTrue(inset[0].x > quad[0].x)
    assertTrue(inset[0].y > quad[0].y)
    assertTrue(inset[1].x < quad[1].x)
    assertTrue(inset[1].y > quad[1].y)
    assertTrue(inset[2].x < quad[2].x)
    assertTrue(inset[2].y < quad[2].y)
    assertTrue(inset[3].x > quad[3].x)
    assertTrue(inset[3].y < quad[3].y)
    // Inside the frame.
    for (p in inset) {
      assertTrue(p.x in 0.0..1.0)
      assertTrue(p.y in 0.0..1.0)
    }
  }

  @Test
  fun `a collapsing negative outset abstains instead of inverting`() {
    val w = 400
    val h = 300
    val quad = listOf(
      EditMath.NPoint(0.45, 0.45),
      EditMath.NPoint(0.55, 0.45),
      EditMath.NPoint(0.55, 0.55),
      EditMath.NPoint(0.45, 0.55)
    )
    // -60 % of the diagonal swallows a 10 %-wide quad: no quad, no crop.
    assertNull(AutoCorrect.rescueQuadFor(quad, w, h, -60.0))
  }

  @Test
  fun `L1 rescue is enabled at 0_75 on the user table`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull("fixture: classic finds nothing", AutoCorrect.correct(blank, w, h).quad)
    val quad = insetQuad()
    val l1 = AutoCorrect.CropPolicy.fromLevel(1, userVersion)
    val above = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.76) },
      cropPolicy = l1
    )
    assertNotNull("user L1 must rescue at 0.76", above.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, above.cornerSource)
    val below = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.74) },
      cropPolicy = l1
    )
    assertNull("user L1 must abstain at 0.74", below.quad)
    // The shipped v4 L1 keeps the rescue off at the same confidence.
    val shippedL1 = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.76) },
      cropPolicy = AutoCorrect.CropPolicy.PRESETS_V4[0]
    )
    assertNull("shipped v4 L1 stays rescue-off at 0.76", shippedL1.quad)
  }

  @Test
  fun `L5 rescue applies the un-inset quad end to end`() {
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val quad = insetQuad()
    // NOTE: 0.61 clears the 0.60 [AutoCorrect.QUAD_MIN_CONFIDENCE] accept
    // floor the rescue quad must also pass (see the accept-floor test).
    val got = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.61) },
      cropPolicy = AutoCorrect.CropPolicy.fromLevel(5, userVersion)
    )
    assertNotNull("user L5 must rescue at 0.61", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, got.cornerSource)
    // Follow-up decision: L5 margin 0.0 % — no inset into the page, the
    // clamped model quad applies as-is with no outset recorded.
    assertEquals(0.0, got.cornerOutsetPct, 1e-9)
    for (i in 0 until 4) {
      assertEquals("applied corner $i.x is the model corner", quad[i].x, got.quad!![i].x, 1e-9)
      assertEquals("applied corner $i.y is the model corner", quad[i].y, got.quad!![i].y, 1e-9)
    }
    assertTrue(EditMath.isValidQuad(got.quad!!))
  }

  @Test
  fun `L4 rescue needs 0_61 and L5 threshold equals the accept floor`() {
    // Follow-up decision: L4 0.59 -> 0.61, L5 0.50 -> 0.60.
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val quad = insetQuad()
    val l4 = AutoCorrect.CropPolicy.fromLevel(4, userVersion)
    assertEquals(0.61, l4.rescueThreshold!!, 1e-9)
    val at060 = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.60) },
      cropPolicy = l4
    )
    assertNull("user L4 must abstain at 0.60 (below 0.61)", at060.quad)
    val at061 = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.61) },
      cropPolicy = l4
    )
    assertNotNull("user L4 must rescue at 0.61", at061.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, at061.cornerSource)
    // L5 0.60 == the accept floor: no masking gap anymore (the 0.50
    // threshold never fired below 0.60 anyway, so 0.60 behaves
    // identically while stating the real gate).
    val l5 = AutoCorrect.CropPolicy.fromLevel(5, userVersion)
    assertEquals(0.60, l5.rescueThreshold!!, 1e-9)
    assertEquals(AutoCorrect.QUAD_MIN_CONFIDENCE, l5.rescueThreshold!!, 1e-9)
    val l5at060 = AutoCorrect.correct(
      blank, w, h,
      cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.60) },
      cropPolicy = l5
    )
    assertNotNull("user L5 must rescue at exactly 0.60", l5at060.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, l5at060.cornerSource)
  }

  @Test
  fun `below-floor votes abstain at every user level`() {
    // Every user-table rescue threshold (0.75/0.65/0.62/0.61/0.60)
    // sits at or above the unchanged 0.60 accept floor
    // [AutoCorrect.QUAD_MIN_CONFIDENCE], so a 0.55 vote selects no
    // rescue at any level (L5 0.60 == the floor: no masking gap).
    val w = 320
    val h = 240
    val blank = IntArray(w * h) { 0xFF808080.toInt() }
    val quad = insetQuad()
    for (level in 1..5) {
      val got = AutoCorrect.correct(
        blank, w, h,
        cornerModel = AutoCorrect.CornerModel { _, _, _ -> guess(quad, 0.55) },
        cropPolicy = AutoCorrect.CropPolicy.fromLevel(level, userVersion)
      )
      assertNull("user L$level must abstain at 0.55 (accept floor)", got.quad)
    }
  }

  @Test
  fun `user table stays monotonic from prudent to decided`() {
    val table = AutoCorrect.CropPolicy.PRESETS_V4_USER
    for (i in 0 until 4) {
      val lo = table[i]
      val hi = table[i + 1]
      assertTrue(
        "L${i + 1}->L${i + 2} rescue never tightens",
        hi.rescueThreshold!! <= lo.rescueThreshold!!
      )
      assertTrue(
        "L${i + 1}->L${i + 2} outset never widens",
        hi.rescueOutsetPct <= lo.rescueOutsetPct &&
          hi.hullOutsetPct <= lo.hullOutsetPct
      )
    }
  }
}
