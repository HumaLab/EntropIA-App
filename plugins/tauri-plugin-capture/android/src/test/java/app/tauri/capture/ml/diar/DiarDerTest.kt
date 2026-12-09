package app.tauri.capture.ml.diar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 S8: the DER scorer used by the parity test, ported from
 * `scripts/ml-bench/diar/diar_common.py` (frame-based 10 ms NIST-style
 * DER with optimal hyp->ref mapping and collar handling). The 8 cases
 * mirror `score_diar.py --selftest` exactly.
 */
class DiarDerTest {

  private fun check(
    ref: List<Triple<Double, Double, String>>,
    hyp: List<Triple<Double, Double, String>>,
    collar: Double,
    want: Double
  ) {
    val got = DiarDer.der(ref, hyp, collar).der
    assertTrue("want=$want got=$got", Math.abs(got - want) <= 1e-9)
  }

  @Test
  fun `perfect match with permuted labels scores zero`() {
    check(
      listOf(Triple(0.0, 2.0, "A"), Triple(2.0, 4.0, "B")),
      listOf(Triple(0.0, 2.0, "X"), Triple(2.0, 4.0, "Y")),
      0.0, 0.0
    )
  }

  @Test
  fun `pure false alarm`() {
    check(
      listOf(Triple(0.0, 2.0, "A")),
      listOf(Triple(0.0, 2.0, "A"), Triple(2.0, 4.0, "B")),
      0.0, 1.0
    )
  }

  @Test
  fun `pure miss`() {
    check(
      listOf(Triple(0.0, 2.0, "A")),
      listOf(Triple(0.0, 1.0, "A")),
      0.0, 0.5
    )
  }

  @Test
  fun `swapped labels score zero after mapping`() {
    check(
      listOf(Triple(0.0, 2.0, "A"), Triple(2.0, 4.0, "B")),
      listOf(Triple(0.0, 2.0, "B"), Triple(2.0, 4.0, "A")),
      0.0, 0.0
    )
  }

  @Test
  fun `merged speakers count confusion`() {
    val ref = listOf(Triple(0.0, 3.0, "A"), Triple(3.0, 5.0, "B"))
    val hyp = listOf(Triple(0.0, 5.0, "A"))
    check(ref, hyp, 0.0, 0.4)
    val d = DiarDer.der(ref, hyp, 0.0)
    assertTrue("confusion=${d.confusion}", Math.abs(d.confusion - 2.0) <= 1e-9)
    assertEquals(0.0, d.miss, 1e-9)
    assertEquals(0.0, d.fa, 1e-9)
  }

  @Test
  fun `overlap against a single-speaker hypothesis`() {
    check(
      listOf(Triple(0.0, 2.0, "A"), Triple(1.0, 3.0, "B")),
      listOf(Triple(0.0, 3.0, "A")),
      0.0, 0.5
    )
  }

  @Test
  fun `collar forgives boundary shifts`() {
    check(
      listOf(Triple(0.0, 2.0, "A"), Triple(2.0, 4.0, "B")),
      listOf(Triple(0.0, 2.1, "A"), Triple(2.1, 4.0, "B")),
      0.25, 0.0
    )
  }

  @Test
  fun `no collar scores the boundary shift`() {
    check(
      listOf(Triple(0.0, 2.0, "A"), Triple(2.0, 4.0, "B")),
      listOf(Triple(0.0, 2.1, "A"), Triple(2.1, 4.0, "B")),
      0.0, 0.025
    )
  }
}
