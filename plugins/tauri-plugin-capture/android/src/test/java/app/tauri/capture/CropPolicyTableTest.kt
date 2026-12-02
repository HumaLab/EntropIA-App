package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T19 S5-S8: the «Recorte automático» preset table is keyed by the
 * ACTIVE corner model version.
 *
 * - The legacy table ([AutoCorrect.CropPolicy.PRESETS]) stays
 *   byte-identical (0.1.4-0.1.8 gates calibrated for `a72a7cf`):
 *   existing callers without a version behave exactly as before.
 * - The v3 table ([AutoCorrect.CropPolicy.PRESETS_V3]) carries the
 *   recalibrated gates on v3's confidence scale (rescue 0.45,
 *   containment 0.45, model floor 0.40, rescue outset 1.25 %;
 *   measured on the 169-photo user GT, see
 *   `/tmp/entropia-ml/user_gt/recalibration.md`).
 * - Selection reads the spec that actually runs
 *   (`ModelStore.activeSpec` version): v3 weights -> v3 table,
 *   legacy weights / no version / unknown version -> legacy table
 *   (highest gates = most prudent, S6-safe until calibrated).
 * - Every level stays monotonic (L1 most prudent -> L5 most decided).
 * - The v3 fixture pins the field fix: with classic missing and a
 *   mid-scale v3 vote (0.50), the rescue fires at L5 but not at L1.
 */
class CropPolicyTableTest {

  private fun levels(table: List<AutoCorrect.CropPolicy>): List<AutoCorrect.CropPolicy> =
    // The shipped T24 table is no longer reachable by version (v4
    // selects the T27 user table); pin its own rows directly.
    if (table === AutoCorrect.CropPolicy.PRESETS_V4) table
    else (1..5).map { AutoCorrect.CropPolicy.fromLevel(it, versionFor(table)) }

  private fun versionFor(table: List<AutoCorrect.CropPolicy>): String? =
    when (table) {
      AutoCorrect.CropPolicy.PRESETS_V4_USER -> AutoCorrect.CORNER_MODEL_V4_VERSION
      AutoCorrect.CropPolicy.PRESETS_V3 -> AutoCorrect.CORNER_MODEL_V3_VERSION
      else -> "a72a7cf"
    }

  @Test
  fun `legacy table stays byte-identical`() {
    val presets = AutoCorrect.CropPolicy.PRESETS
    assertEquals(5, presets.size)
    // (agreementIou, modelMinConf, highAgreementIou, rescue, rescueOutset, hullOutset)
    val l1 = presets[0]
    assertEquals(0.80, l1.agreementIou, 1e-9)
    assertEquals(0.50, l1.modelMinConf, 1e-9)
    assertNull(l1.highAgreementIou)
    assertNull(l1.rescueThreshold)
    assertEquals(1.0, l1.rescueOutsetPct, 1e-9)
    assertEquals(2.4, l1.hullOutsetPct, 1e-9)
    val l2 = presets[1]
    assertEquals(0.93, l2.highAgreementIou!!, 1e-9)
    assertEquals(0.80, l2.rescueThreshold!!, 1e-9)
    val l3 = presets[2]
    assertEquals(0.90, l3.highAgreementIou!!, 1e-9)
    assertEquals(0.80, l3.rescueThreshold!!, 1e-9)
    assertEquals(0.70, l3.containmentThreshold!!, 1e-9)
    val l4 = presets[3]
    assertEquals(0.88, l4.highAgreementIou!!, 1e-9)
    assertEquals(0.80, l4.rescueThreshold!!, 1e-9)
    assertEquals(1.5, l4.hullOutsetPct, 1e-9)
    val l5 = presets[4]
    assertEquals(0.75, l5.rescueThreshold!!, 1e-9)
    assertEquals(0.5, l5.hullOutsetPct, 1e-9)
    // fromLevel without a version keeps serving the legacy table.
    for (level in 1..5) {
      assertTrue(
        "L$level without version must be the legacy preset",
        AutoCorrect.CropPolicy.fromLevel(level) === presets[level - 1]
      )
    }
  }

  @Test
  fun `table selection follows the active model version`() {
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("a72a7cf") === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor(null) === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("unknown") === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor(AutoCorrect.CORNER_MODEL_V3_VERSION) ===
        AutoCorrect.CropPolicy.PRESETS_V3
    )
    assertEquals("legacy-v1", AutoCorrect.tableIdFor("a72a7cf"))
    assertEquals("legacy-v1", AutoCorrect.tableIdFor(null))
    assertEquals("v3-v1", AutoCorrect.tableIdFor(AutoCorrect.CORNER_MODEL_V3_VERSION))
  }

  @Test
  fun `v3 table carries the recalibrated gates`() {
    val presets = AutoCorrect.CropPolicy.PRESETS_V3
    assertEquals(5, presets.size)
    for (level in 1..5) {
      val p = presets[level - 1]
      assertEquals("L$level agreement", 0.80, p.agreementIou, 1e-9)
      assertEquals("L$level model floor", 0.40, p.modelMinConf, 1e-9)
      assertEquals("L$level rescue outset", 1.25, p.rescueOutsetPct, 1e-9)
    }
    assertNull(presets[0].highAgreementIou)
    assertNull(presets[0].rescueThreshold)
    assertNull(presets[0].containmentThreshold)
    assertEquals(0.93, presets[1].highAgreementIou!!, 1e-9)
    assertEquals(0.45, presets[1].rescueThreshold!!, 1e-9)
    assertEquals(0.45, presets[1].containmentThreshold!!, 1e-9)
    for (level in 2..5) {
      val p = presets[level - 1]
      assertEquals("L$level rescue", 0.45, p.rescueThreshold!!, 1e-9)
      assertEquals("L$level containment", 0.45, p.containmentThreshold!!, 1e-9)
    }
    assertEquals(0.90, presets[2].highAgreementIou!!, 1e-9)
    assertEquals(0.88, presets[3].highAgreementIou!!, 1e-9)
    assertEquals(0.88, presets[4].highAgreementIou!!, 1e-9)
    assertEquals(2.4, presets[0].hullOutsetPct, 1e-9)
    assertEquals(2.4, presets[1].hullOutsetPct, 1e-9)
    assertEquals(2.4, presets[2].hullOutsetPct, 1e-9)
    assertEquals(1.5, presets[3].hullOutsetPct, 1e-9)
    assertEquals(0.5, presets[4].hullOutsetPct, 1e-9)
  }

  @Test
  fun `both tables stay monotonic`() {
    for (table in listOf(
      AutoCorrect.CropPolicy.PRESETS,
      AutoCorrect.CropPolicy.PRESETS_V3,
      AutoCorrect.CropPolicy.PRESETS_V4,
      AutoCorrect.CropPolicy.PRESETS_V4_USER
    )) {
      // Higher gates never tighten with the level: agreement/model
      // floor flat or looser, HI/rescue/containment null (off) only at
      // L1 then non-tightening, hull outset flat or tighter.
      val polys = levels(table)
      for (i in 0 until 4) {
        val lo = polys[i]
        val hi = polys[i + 1]
        assertTrue("L${i + 1}->L${i + 2} agreement", hi.agreementIou <= lo.agreementIou)
        assertTrue("L${i + 1}->L${i + 2} model floor", hi.modelMinConf <= lo.modelMinConf)
        if (lo.highAgreementIou != null) {
          assertNotNull("L${i + 2} HI", hi.highAgreementIou)
          assertTrue(
            "L${i + 1}->L${i + 2} HI",
            hi.highAgreementIou!! <= lo.highAgreementIou!!
          )
        }
        if (lo.rescueThreshold != null) {
          assertNotNull("L${i + 2} rescue", hi.rescueThreshold)
          assertTrue(
            "L${i + 1}->L${i + 2} rescue",
            hi.rescueThreshold!! <= lo.rescueThreshold!!
          )
        }
        if (lo.containmentThreshold != null) {
          assertNotNull("L${i + 2} containment", hi.containmentThreshold)
          assertTrue(
            "L${i + 1}->L${i + 2} containment",
            hi.containmentThreshold!! <= lo.containmentThreshold!!
          )
        }
        assertTrue(
          "L${i + 1}->L${i + 2} hull outset",
          hi.hullOutsetPct <= lo.hullOutsetPct
        )
      }
    }
  }

  /**
   * Field fix (AGN 1917): classic finds no page, the v3 vote sits at
   * 0.65 (mid-scale: below the legacy 0.75 rescue, above the 0.60
   * accept floor). The v3 table rescues at L5 («Decidido») and abstains
   * at L1 («Prudente»); the legacy table abstains at both.
   */
  @Test
  fun `v3 rescue fires at L5 but not at L1 on a mid-scale vote`() {
    val w = 320
    val h = 240
    // Blank desk: the classic pipeline finds no page.
    val pixels = IntArray(w * h) { 0xFF808080.toInt() }
    assertNull(AutoCorrect.correct(pixels, w, h).quad)
    val quad = listOf(
      EditMath.NPoint(0.20, 0.20),
      EditMath.NPoint(0.80, 0.20),
      EditMath.NPoint(0.80, 0.80),
      EditMath.NPoint(0.20, 0.80)
    )
    val model = AutoCorrect.CornerModel { _, _, _ ->
      AutoCorrect.CornerGuess(
        quad = quad,
        confidence = 0.65,
        modelId = "docquadnet-256",
        modelVersion = AutoCorrect.CORNER_MODEL_V3_VERSION,
        modelSha256 = "ec003f57"
      )
    }
    val l1 = AutoCorrect.correct(
      pixels, w, h, null, null, 0, 0, null, model,
      AutoCorrect.CropPolicy.fromLevel(1, AutoCorrect.CORNER_MODEL_V3_VERSION)
    )
    assertNull("v3 L1 must abstain on a mid-scale rescue-only vote", l1.quad)
    val l5 = AutoCorrect.correct(
      pixels, w, h, null, null, 0, 0, null, model,
      AutoCorrect.CropPolicy.fromLevel(5, AutoCorrect.CORNER_MODEL_V3_VERSION)
    )
    assertNotNull("v3 L5 must rescue a mid-scale vote", l5.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, l5.cornerSource)
    val legacyL5 = AutoCorrect.correct(
      pixels, w, h, null, null, 0, 0, null, model,
      AutoCorrect.CropPolicy.fromLevel(5, "a72a7cf")
    )
    assertNull("legacy L5 must abstain on a 0.65 vote (0.75 gate)", legacyL5.quad)
  }
}
