package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T4 S2 pure decision logic for precise GPS (no Play services).
 * Freshest fix not older than 2 minutes wins; otherwise capture
 * without location and never block. GPS off always strips.
 */
class GpsLocationTest {

  private fun fix(timeMs: Long, provider: String = "gps"): GpsLocation.Fix {
    return GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      altitude = 43.0,
      timestampMs = timeMs,
      provider = provider
    )
  }

  @Test
  fun `fresh fix within two minutes is fresh`() {
    assertTrue(GpsLocation.isFresh(1_000_000L, 1_000_000L - 60_000L))
    assertTrue(GpsLocation.isFresh(1_000_000L, 1_000_000L - 120_000L))
  }

  @Test
  fun `stale fix older than two minutes is not fresh`() {
    assertFalse(GpsLocation.isFresh(1_000_000L, 1_000_000L - 120_001L))
    assertFalse(GpsLocation.isFresh(1_000_000L, 1_000_000L - 600_000L))
  }

  @Test
  fun `future fix is not fresh`() {
    assertFalse(GpsLocation.isFresh(1_000_000L, 1_000_000L + 1_000L))
  }

  @Test
  fun `chooses the freshest fix across providers`() {
    val now = 2_000_000L
    val old = fix(now - 90_000L, "gps")
    val fresh = fix(now - 10_000L, "network")
    assertEquals(fresh, GpsLocation.chooseFix(now, listOf(old, fresh)))
  }

  @Test
  fun `ignores stale fixes when choosing`() {
    val now = 2_000_000L
    val stale = fix(now - 300_000L, "gps")
    assertEquals(null, GpsLocation.chooseFix(now, listOf(stale)))
    val fresh = fix(now - 5_000L, "gps")
    assertEquals(fresh, GpsLocation.chooseFix(now, listOf(stale, fresh)))
  }

  @Test
  fun `gps off never writes even with a fresh fix`() {
    val now = 3_000_000L
    val fresh = fix(now - 1_000L)
    assertFalse(GpsLocation.shouldWriteLocation(false, fresh, now))
    assertEquals("none", GpsLocation.locationStatus(false, fresh, now))
  }

  @Test
  fun `gps on with fresh fix writes`() {
    val now = 3_000_000L
    val fresh = fix(now - 1_000L)
    assertTrue(GpsLocation.shouldWriteLocation(true, fresh, now))
    assertEquals("written", GpsLocation.locationStatus(true, fresh, now))
  }

  @Test
  fun `gps on without fix or with stale fix captures without location`() {
    val now = 3_000_000L
    assertFalse(GpsLocation.shouldWriteLocation(true, null, now))
    assertEquals("none", GpsLocation.locationStatus(true, null, now))
    val stale = fix(now - 500_000L)
    assertFalse(GpsLocation.shouldWriteLocation(true, stale, now))
    assertEquals("none", GpsLocation.locationStatus(true, stale, now))
  }

  @Test
  fun `edits keep location only when gps is on`() {
    assertTrue(GpsLocation.shouldKeepLocationForEdit(true))
    assertFalse(GpsLocation.shouldKeepLocationForEdit(false))
  }

  @Test
  fun `effectiveGps needs requested plus native switch plus fine grant`() {
    // All 8 combos: off when native off even if requested + granted.
    for (requested in listOf(false, true)) {
      for (native in listOf(false, true)) {
        for (fine in listOf(false, true)) {
          assertEquals(requested && native && fine, GpsLocation.effectiveGps(requested, native, fine))
        }
      }
    }
  }

  @Test
  fun `usable fix requires fresh gps or accurate non-gps`() {
    val now = 4_000_000L
    val gpsNoAccuracy = fix(now - 1_000L, "gps")
    assertTrue(GpsLocation.isUsableFix(gpsNoAccuracy, now))
    val networkAccurate = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now - 1_000L,
      provider = "network",
      accuracyM = 50f
    )
    assertTrue(GpsLocation.isUsableFix(networkAccurate, now))
    val networkPoor = networkAccurate.copy(accuracyM = 50.1f)
    assertFalse(GpsLocation.isUsableFix(networkPoor, now))
    val networkUnknown = networkAccurate.copy(accuracyM = null)
    assertFalse(GpsLocation.isUsableFix(networkUnknown, now))
  }

  @Test
  fun `usable fix freshness boundary is 120000 accepted 120001 rejected`() {
    val now = 5_000_000L
    val atBoundary = fix(now - 120_000L, "gps")
    assertTrue(GpsLocation.isUsableFix(atBoundary, now))
    assertEquals(atBoundary, GpsLocation.chooseUsableFix(now, listOf(atBoundary)))
    val justStale = fix(now - 120_001L, "gps")
    assertFalse(GpsLocation.isUsableFix(justStale, now))
    assertEquals(null, GpsLocation.chooseUsableFix(now, listOf(justStale)))
  }

  @Test
  fun `usable fix prefers freshest precise fix over fresher coarse one`() {
    val now = 6_000_000L
    val precise = fix(now - 60_000L, "gps")
    val coarseFresh = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now - 1_000L,
      provider = "network",
      accuracyM = 200f
    )
    assertEquals(precise, GpsLocation.chooseUsableFix(now, listOf(precise, coarseFresh)))
    assertFalse(GpsLocation.shouldWriteLocation(true, coarseFresh, now))
    assertEquals("none", GpsLocation.locationStatus(true, coarseFresh, now))
  }

  @Test
  fun `gps timestamp formats are stable UTC`() {
    // 2026-11-24T12:00:00Z
    val timeMs = 1795521600000L
    assertEquals("2026:11:24", GpsLocation.formatGpsDateStamp(timeMs))
    assertEquals("12/1,0/1,0/1", GpsLocation.formatGpsTimestamp(timeMs))
  }

  @Test
  fun `coordinate transport uses NaN for a missing fix`() {
    // R6 S6: the double-array extras carry NaN where a page has no fix;
    // the plugin maps NaN to null and the UI treats it as no fix.
    assertTrue(GpsLocation.isFixCoord(-34.90569))
    assertFalse(GpsLocation.isFixCoord(Double.NaN))
    assertEquals(-34.90569, GpsLocation.coordOrNaN(-34.90569), 0.0)
    assertTrue(GpsLocation.coordOrNaN(null).isNaN())
  }
}
