package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T12 B S5: curvature gate ([UvDocGate], pure JVM).
 *
 * The gate is ADVISORY ONLY (precision ~0.5, handwriting wander fires
 * the fan): it feeds the «Página curva detectada» suggestion chip and
 * the manual «Aplanar página» toggle, never an automatic dewarp. The
 * decision rule mirrors `scripts/uvdoc/gate.py::gate_score`
 * (`nlines >= 5 AND (angvar >= T_ANG OR |tilt| >= T_TILT)`, coverage 0
 * abstains); the rows below are Python-computed `page_metrics` from
 * `/tmp/uvdoc_run/eval_*.json`, so the decisions pin parity with the
 * evaluation (see `scripts/uvdoc/results.md` §4.1).
 */
class UvDocGateTest {

  private fun metrics(
    nlines: Int,
    angvar: Double,
    tilt: Double,
    coverage: Double
  ) = UvDocGate.Metrics(
    bow = 0.0, angvar = angvar, tilt = tilt, kink = 0.0,
    coverage = coverage, nlines = nlines, hcv = 0.0
  )

  @Test
  fun `gate thresholds match the recommended operating point`() {
    assertEquals(0.005, UvDocGate.T_ANG, 1e-12)
    assertEquals(0.1, UvDocGate.T_TILT, 1e-12)
  }

  @Test
  fun `flat clipping with one line stays silent`() {
    // DSC00375 (capturas_eval, clipping, flat): nlines=1 -> abstain.
    val m = metrics(nlines = 1, angvar = 0.0, tilt = 0.0, coverage = 0.0)
    assertEquals(0.0, UvDocGate.score(m), 1e-12)
    assertFalse(UvDocGate.isCurved(m))
  }

  @Test
  fun `handwriting fan fires the gate (known confounder, advisory)`() {
    // DSC05188 (capturas_eval, flat single): handwriting wander fans
    // the directions (angvar 0.01078 >= 0.005) -> the gate fires even
    // though the page is flat. Advisory-only by design.
    val m = metrics(nlines = 15, angvar = 0.01078, tilt = 0.0294, coverage = 0.625)
    assertEquals(1.0, UvDocGate.score(m), 1e-12)
    assertTrue(UvDocGate.isCurved(m))
  }

  @Test
  fun `printed spread fires through the fan`() {
    // DSC05189 (capturas_eval): 36 lines, angvar 0.017 -> curved vote.
    val m = metrics(nlines = 36, angvar = 0.017, tilt = 0.0, coverage = 1.0)
    assertEquals(1.0, UvDocGate.score(m), 1e-12)
    assertTrue(UvDocGate.isCurved(m))
  }

  @Test
  fun `curved volume with a mild fan stays silent at the fan gate`() {
    // foto_00001 (field50 spread, curved): angvar 0.00195 < 0.005 and
    // no mirror tilt -> the gate misses it (a §4.4 false negative that
    // costs nothing: UVDoc barely changes straight-line pages).
    val m = metrics(nlines = 16, angvar = 0.00195, tilt = 0.0, coverage = 0.48485)
    assertEquals(0.0, UvDocGate.score(m), 1e-12)
    assertFalse(UvDocGate.isCurved(m))
  }

  @Test
  fun `two lines abstain whatever the fan`() {
    // foto_00003 (field50, flat): nlines=2 -> abstain.
    val m = metrics(nlines = 2, angvar = 0.0, tilt = 0.0, coverage = 0.0)
    assertEquals(0.0, UvDocGate.score(m), 1e-12)
    assertFalse(UvDocGate.isCurved(m))
  }

  @Test
  fun `mirror tilt alone fires the gate`() {
    val m = metrics(nlines = 20, angvar = 0.001, tilt = 0.15, coverage = 1.0)
    assertEquals(1.0, UvDocGate.score(m), 1e-12)
    assertTrue(UvDocGate.isCurved(m))
  }

  @Test
  fun `lite estimator runs on garbage and on plain pages`() {
    // Never throws; a blank frame has no lines -> silent.
    val blank = IntArray(160 * 120) { 0xFFFFFFFF.toInt() }
    val m = UvDocGate.pageMetricsLite(blank, 160, 120)
    assertEquals(0, m.nlines)
    assertFalse(UvDocGate.isCurved(m))
    assertEquals(0, UvDocGate.pageMetricsLite(IntArray(0), 0, 0).nlines)
  }

  @Test
  fun `lite estimator sees straight printed lines without firing`() {
    // Five straight dark bars on white: lines found, no fan, no tilt.
    val w = 200
    val h = 160
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    for (line in 0 until 5) {
      val y = 20 + line * 24
      for (x in 20 until w - 20) {
        px[y * w + x] = 0xFF000000.toInt()
        px[(y + 1) * w + x] = 0xFF000000.toInt()
      }
    }
    val m = UvDocGate.pageMetricsLite(px, w, h)
    assertTrue("expected line support, got ${m.nlines}", m.nlines >= 5)
    assertFalse(UvDocGate.isCurved(m))
  }
}
