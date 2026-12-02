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
  fun `future fix within tolerance is fresh`() {
    // Samsung S22 GPS stack runs ahead of the wall clock (logcat-1128
    // wallAgeMs=-174/-136 rejected as `none`): moderate future skew is
    // clock skew, tolerated like the session cache already does. Beyond
    // FUTURE_TOLERANCE_MS stays rejected (pinned below).
    assertTrue(GpsLocation.isFresh(1_000_000L, 1_000_000L + 1_000L))
    assertTrue(GpsLocation.isFresh(1_000_000L, 1_000_000L + 60_000L))
    assertFalse(GpsLocation.isFresh(1_000_000L, 1_000_000L + 61_000L))
  }

  // ----------------------------------------------------------------
  // Samsung S22 GPS ahead of wall clock (logcat-1128): wallAgeMs=-174
  // and -136 were rejected as `none`. Same 60 s future tolerance as
  // the session cache, consistently in every pure-logic path.
  // ----------------------------------------------------------------

  @Test
  fun `gps fix milliseconds ahead of wall clock stays fresh and precise`() {
    val now = 9_000_000L
    val minus174 = fix(now + 174L, "gps")
    val minus136 = fix(now + 136L, "gps")
    assertTrue(GpsLocation.isFresh(now, minus174.timestampMs))
    assertTrue(GpsLocation.isFresh(now, minus136.timestampMs))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(minus174, now))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(minus136, now))
    assertTrue(GpsLocation.isUsableFix(minus174, now))
    assertTrue(GpsLocation.shouldWriteLocation(true, minus174, now))
    assertEquals("written", GpsLocation.locationStatus(true, minus174, now))
    assertEquals(minus174, GpsLocation.chooseUsableFix(now, listOf(minus174, minus136)))
    assertEquals(minus174, GpsLocation.chooseBestFix(now, listOf(minus174, minus136)))
  }

  @Test
  fun `future tolerance boundary is sixty seconds`() {
    val now = 9_000_000L
    val edge = fix(now + 60_000L, "gps")
    assertTrue(GpsLocation.isFresh(now, edge.timestampMs))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(edge, now))
    val beyond = fix(now + 61_000L, "gps")
    assertFalse(GpsLocation.isFresh(now, beyond.timestampMs))
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(beyond, now))
    assertFalse(GpsLocation.isUsableFix(beyond, now))
    assertFalse(GpsLocation.shouldWriteLocation(true, beyond, now))
    assertEquals("none", GpsLocation.locationStatus(true, beyond, now))
    assertEquals(null, GpsLocation.chooseUsableFix(now, listOf(beyond)))
    assertEquals(null, GpsLocation.chooseBestFix(now, listOf(beyond)))
  }

  @Test
  fun `stale rejection unchanged beyond two minutes`() {
    val now = 9_000_000L
    val stale = fix(now - 120_001L, "gps")
    assertFalse(GpsLocation.isFresh(now, stale.timestampMs))
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(stale, now))
    assertEquals(null, GpsLocation.chooseFix(now, listOf(stale)))
    assertEquals(null, GpsLocation.chooseUsableFix(now, listOf(stale)))
  }

  @Test
  fun `future tolerance keeps accuracy rules unchanged`() {
    val now = 9_000_000L
    val poor = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now + 174L,
      provider = "network",
      accuracyM = 800f
    )
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(poor, now))
    assertEquals("none", GpsLocation.locationStatus(true, poor, now))
    val coarse = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now + 174L,
      provider = "network",
      accuracyM = 200f
    )
    assertEquals(GpsLocation.FixTier.COARSE, GpsLocation.fixTier(coarse, now))
    assertEquals("approximate", GpsLocation.locationStatus(true, coarse, now))
  }

  @Test
  fun `elapsed realtime age is preferred when available`() {
    val now = 9_000_000L
    val nowElapsed = 500_000_000_000L
    // Wall stamp 90 s in the future (beyond tolerance) but the
    // skew-free elapsed age says 5 s old: fresh and precise.
    val skewed = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now + 90_000L,
      provider = "gps",
      elapsedRealtimeNanos = nowElapsed - 5_000_000_000L
    )
    assertTrue(GpsLocation.isFresh(now, skewed, nowElapsed))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(skewed, now, nowElapsed))
    assertEquals("written", GpsLocation.locationStatus(true, skewed, now, nowElapsed))
    // Wall stamp fresh but elapsed age older than two minutes: stale.
    val old = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now - 1_000L,
      provider = "gps",
      elapsedRealtimeNanos = nowElapsed - 130_000_000_000L
    )
    assertFalse(GpsLocation.isFresh(now, old, nowElapsed))
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(old, now, nowElapsed))
    assertEquals("none", GpsLocation.locationStatus(true, old, now, nowElapsed))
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
    // S6 coarse fallback: a 200 m fix is no longer precise, but it is an
    // honest approximate write (recorded with its accuracy), never "none".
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
    assertEquals(precise, GpsLocation.chooseBestFix(now, listOf(precise, coarseFresh)))
    assertFalse(GpsLocation.isUsableFix(coarseFresh, now))
    assertTrue(GpsLocation.shouldWriteLocation(true, coarseFresh, now))
    assertEquals("approximate", GpsLocation.locationStatus(true, coarseFresh, now))
  }

  @Test
  fun `gps timestamp formats are stable UTC`() {
    // T15 P1: ExifInterface 1.3.7 only accepts `HH:mm:ss` for
    // TAG_GPS_TIMESTAMP (its GPS_TIMESTAMP_PATTERN is
    // `^(\d{2}):(\d{2}):(\d{2})$` and it normalizes to the rational
    // form itself); the old `H/1,M/1,S/1` output was dropped with
    // `Invalid value for GPSTimeStamp` on every GPS write.
    // 2026-11-24T12:00:00Z
    val timeMs = 1795521600000L
    assertEquals("2026:11:24", GpsLocation.formatGpsDateStamp(timeMs))
    assertEquals("12:00:00", GpsLocation.formatGpsTimestamp(timeMs))
  }

  @Test
  fun `gps timestamp zero pads single digit components`() {
    // T15 P1 logcat-1128 line 105579: a 04:30:42 UTC capture emitted
    // `4/1,30/1,42/1` and the GPS time was lost. It must travel as
    // `04:30:42`, which ExifInterface accepts and stores as `4/1,30/1,42/1`.
    // 2026-11-28T04:30:42Z
    assertEquals("04:30:42", GpsLocation.formatGpsTimestamp(1795840242000L))
    // 2026-11-24T04:05:06Z: single-digit hour, minute and second.
    assertEquals("04:05:06", GpsLocation.formatGpsTimestamp(1795493106000L))
  }

  @Test
  fun `gps timestamp covers midnight and end of day in UTC`() {
    // 2026-11-24T00:00:00Z and 2026-11-24T23:59:59Z. Epoch zero pins
    // the UTC basis: any default-timezone leak would shift these.
    assertEquals("00:00:00", GpsLocation.formatGpsTimestamp(1795478400000L))
    assertEquals("2026:11:24", GpsLocation.formatGpsDateStamp(1795478400000L))
    assertEquals("23:59:59", GpsLocation.formatGpsTimestamp(1795564799000L))
    assertEquals("00:00:00", GpsLocation.formatGpsTimestamp(0L))
    assertEquals("1970:01:01", GpsLocation.formatGpsDateStamp(0L))
  }

  @Test
  fun `session cache keeps a usable fix when a coarse delivery follows`() {
    // P33 field evidence: shot N written, shot N+1 without location,
    // seconds apart. A coarse NETWORK delivery must never evict the
    // usable cached fix: the next shot still reads it.
    val cache = GpsLocation.GpsSessionCache()
    val wall = 10_000_000L
    val good = fix(wall - 5_000L, "network").copy(accuracyM = 30f)
    cache.offer("network", good, elapsedMs = 1_000L, wallMs = wall)
    val coarse = fix(wall - 1_000L, "network").copy(accuracyM = 200f)
    cache.offer("network", coarse, elapsedMs = 2_000L, wallMs = wall)
    assertEquals(good, cache.currentFix(elapsedMs = 3_000L, wallMs = wall))
  }

  @Test
  fun `session cache accepts a newer usable fix over an older one`() {
    val cache = GpsLocation.GpsSessionCache()
    val wall = 10_000_000L
    val old = fix(wall - 50_000L, "gps")
    cache.offer("gps", old, elapsedMs = 1_000L, wallMs = wall)
    val fresh = fix(wall - 1_000L, "gps")
    cache.offer("gps", fresh, elapsedMs = 2_000L, wallMs = wall)
    assertEquals(fresh, cache.currentFix(elapsedMs = 3_000L, wallMs = wall))
  }

  @Test
  fun `session cache drops a fix older than sixty seconds of session age`() {
    // Bounded age (60 s): a fix delivered over a minute ago never
    // travels to the next shot, even when its wall clock looks fresh.
    val cache = GpsLocation.GpsSessionCache()
    val wall = 10_000_000L
    val delivered = fix(wall - 61_000L, "gps")
    cache.offer("gps", delivered, elapsedMs = 1_000L, wallMs = wall)
    assertEquals(null, cache.currentFix(elapsedMs = 62_001L, wallMs = wall))
    val recent = fix(wall - 1_000L, "gps")
    cache.offer("gps", recent, elapsedMs = 62_000L, wallMs = wall)
    assertEquals(recent, cache.currentFix(elapsedMs = 62_500L, wallMs = wall))
  }

  @Test
  fun `session cache tolerates gps time ahead of the system clock`() {
    // Location.getTime() comes from the GPS stack, not the system
    // clock: a fix seconds "in the future" is skew, not stale. The
    // monotonic arrival clock governs freshness.
    val cache = GpsLocation.GpsSessionCache()
    val wall = 10_000_000L
    val skewed = fix(wall + 18_000L, "gps")
    cache.offer("gps", skewed, elapsedMs = 1_000L, wallMs = wall)
    assertEquals(skewed, cache.currentFix(elapsedMs = 2_000L, wallMs = wall))
  }

  @Test
  fun `session cache rejects an hours-old last-known seed`() {
    // A seed read at session start counts from its own fix time: an
    // hours-old last-known location is never written, even though it
    // was "just received". Nothing fabricated, ever.
    val cache = GpsLocation.GpsSessionCache()
    val wall = 10_000_000L
    val ancient = fix(wall - 3_600_000L, "gps")
    cache.seed("gps", ancient, elapsedMs = 1_000L, wallMs = wall)
    assertEquals(null, cache.currentFix(elapsedMs = 2_000L, wallMs = wall))
  }

  @Test
  fun `session cache keeps gps off free of fixes`() {
    // The cache itself is provider data; the activity only offers when
    // GPS is on, and shouldWriteLocation still gates every write.
    // A null cache read never writes with GPS off.
    val cache = GpsLocation.GpsSessionCache()
    assertEquals(null, cache.currentFix(elapsedMs = 1_000L, wallMs = 10_000_000L))
    assertFalse(GpsLocation.shouldWriteLocation(false, null, 10_000_000L))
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

  // ----------------------------------------------------------------
  // S6 coarse fallback (honest indoors fix): precise-first, else the
  // best fix within the session age with accuracy up to 500 m, its
  // accuracy recorded. RED: none of this exists yet.
  // ----------------------------------------------------------------

  private fun coarseFix(timeMs: Long, accuracyM: Float, provider: String = "network"): GpsLocation.Fix {
    return GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = timeMs,
      provider = provider,
      accuracyM = accuracyM
    )
  }

  @Test
  fun `coarse fix within cap is a distinct approximate tier`() {
    val now = 7_000_000L
    val coarse = coarseFix(now - 1_000L, 200f)
    assertEquals(GpsLocation.FixTier.COARSE, GpsLocation.fixTier(coarse, now))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(fix(now - 1_000L, "gps"), now))
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(coarseFix(now - 1_000L, 50f), now))
  }

  @Test
  fun `coarse tier rejects beyond cap stale or unknown accuracy`() {
    val now = 7_000_000L
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(coarseFix(now - 1_000L, 500.1f), now))
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(coarseFix(now - 1_000L, 500f).copy(timestampMs = now - 120_001L), now))
    assertEquals(
      GpsLocation.FixTier.UNUSABLE,
      GpsLocation.fixTier(GpsLocation.Fix(latitude = -34.9, longitude = -56.1, timestampMs = now - 1_000L, provider = "network", accuracyM = null), now)
    )
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(coarseFix(now - 1_000L, -5f), now))
    assertEquals(GpsLocation.FixTier.COARSE, GpsLocation.fixTier(coarseFix(now - 1_000L, 500f), now))
  }

  @Test
  fun `fused provider is accuracy gated like any non-gps provider`() {
    val now = 7_000_000L
    assertEquals(GpsLocation.FixTier.PRECISE, GpsLocation.fixTier(coarseFix(now - 1_000L, 30f, "fused"), now))
    assertEquals(GpsLocation.FixTier.COARSE, GpsLocation.fixTier(coarseFix(now - 1_000L, 200f, "fused"), now))
    assertEquals(GpsLocation.FixTier.UNUSABLE, GpsLocation.fixTier(coarseFix(now - 1_000L, 800f, "fused"), now))
  }

  @Test
  fun `best fix is precise first then freshest coarse`() {
    val now = 8_000_000L
    val precise = fix(now - 60_000L, "gps")
    val coarseFresh = coarseFix(now - 1_000L, 200f)
    assertEquals(precise, GpsLocation.chooseBestFix(now, listOf(precise, coarseFresh)))
    assertEquals(coarseFresh, GpsLocation.chooseBestFix(now, listOf(coarseFresh)))
    val coarseOlder = coarseFix(now - 50_000L, 120f)
    assertEquals(coarseFresh, GpsLocation.chooseBestFix(now, listOf(coarseOlder, coarseFresh)))
    assertEquals(null, GpsLocation.chooseBestFix(now, listOf(coarseFix(now - 1_000L, 800f))))
    assertEquals(null, GpsLocation.chooseBestFix(now, listOf(null, null)))
  }

  @Test
  fun `location status is three state precise approximate none`() {
    val now = 8_000_000L
    assertEquals("written", GpsLocation.locationStatus(true, fix(now - 1_000L, "gps"), now))
    assertEquals("approximate", GpsLocation.locationStatus(true, coarseFix(now - 1_000L, 200f), now))
    assertEquals("none", GpsLocation.locationStatus(true, coarseFix(now - 1_000L, 800f), now))
    assertEquals("none", GpsLocation.locationStatus(true, null, now))
    assertEquals("none", GpsLocation.locationStatus(false, coarseFix(now - 1_000L, 200f), now))
  }

  @Test
  fun `shouldWriteLocation covers precise and coarse never stale or off`() {
    val now = 8_000_000L
    assertTrue(GpsLocation.shouldWriteLocation(true, fix(now - 1_000L, "gps"), now))
    assertTrue(GpsLocation.shouldWriteLocation(true, coarseFix(now - 1_000L, 200f), now))
    assertFalse(GpsLocation.shouldWriteLocation(true, coarseFix(now - 1_000L, 800f), now))
    assertFalse(GpsLocation.shouldWriteLocation(true, coarseFix(now - 500_000L, 200f), now))
    assertFalse(GpsLocation.shouldWriteLocation(false, coarseFix(now - 1_000L, 200f), now))
  }

  @Test
  fun `session cache retains a coarse fix when nothing precise exists`() {
    val cache = GpsLocation.GpsSessionCache()
    val wall = 20_000_000L
    val coarse = coarseFix(wall - 5_000L, 200f)
    cache.offer("network", coarse, elapsedMs = 1_000L, wallMs = wall)
    assertEquals(coarse, cache.currentFix(elapsedMs = 2_000L, wallMs = wall))
    assertEquals("approximate", GpsLocation.locationStatus(true, cache.currentFix(elapsedMs = 2_000L, wallMs = wall), wall))
  }

  @Test
  fun `session cache never lets a coarse delivery evict a precise fix`() {
    val cache = GpsLocation.GpsSessionCache()
    val wall = 20_000_000L
    val precise = fix(wall - 30_000L, "gps")
    cache.offer("gps", precise, elapsedMs = 1_000L, wallMs = wall)
    cache.offer("network", coarseFix(wall - 1_000L, 200f), elapsedMs = 2_000L, wallMs = wall)
    assertEquals(precise, cache.currentFix(elapsedMs = 3_000L, wallMs = wall))
  }

  @Test
  fun `session cache precise delivery replaces a coarse fix`() {
    val cache = GpsLocation.GpsSessionCache()
    val wall = 20_000_000L
    cache.offer("network", coarseFix(wall - 20_000L, 200f), elapsedMs = 1_000L, wallMs = wall)
    val precise = fix(wall - 1_000L, "gps")
    cache.offer("gps", precise, elapsedMs = 2_000L, wallMs = wall)
    assertEquals(precise, cache.currentFix(elapsedMs = 3_000L, wallMs = wall))
  }

  @Test
  fun `session cache rejects beyond cap unknown or session stale coarse fixes`() {
    val cache = GpsLocation.GpsSessionCache()
    val wall = 20_000_000L
    cache.offer("network", coarseFix(wall - 1_000L, 800f), elapsedMs = 1_000L, wallMs = wall)
    assertEquals(null, cache.currentFix(elapsedMs = 2_000L, wallMs = wall))
    cache.offer(
      "network",
      GpsLocation.Fix(latitude = -34.9, longitude = -56.1, timestampMs = wall - 1_000L, provider = "network", accuracyM = null),
      elapsedMs = 3_000L, wallMs = wall
    )
    assertEquals(null, cache.currentFix(elapsedMs = 4_000L, wallMs = wall))
    cache.offer("network", coarseFix(wall - 61_000L, 200f), elapsedMs = 5_000L, wallMs = wall)
    assertEquals(null, cache.currentFix(elapsedMs = 66_001L, wallMs = wall))
  }

  /**
   * T29 S6/S7 (user decision): approximate fixes up to the 500 m cap
   * are written «en la ficha y en la foto» — `shouldWriteLocation`
   * admits the cap-inclusive boundary while the ficha status stays
   * `approximate`, and the fix keeps its recorded accuracy (the value
   * `writeLocation` tags as GPSHPositioningError). Beyond the cap
   * nothing is written and no accuracy is invented (unknown accuracy
   * stays unusable, never zero).
   */
  @Test
  fun `t29 approximate fix at the cap writes with its accuracy marked approximate`() {
    val now = 9_000_000L
    val atCap = coarseFix(now - 1_000L, 500f)
    assertTrue(GpsLocation.shouldWriteLocation(true, atCap, now))
    assertEquals("approximate", GpsLocation.locationStatus(true, atCap, now))
    assertEquals(500f, atCap.accuracyM)
  }

  @Test
  fun `t29 beyond the cap nothing is written and no accuracy is invented`() {
    val now = 9_000_000L
    val beyond = coarseFix(now - 1_000L, 500.1f)
    assertFalse(GpsLocation.shouldWriteLocation(true, beyond, now))
    assertEquals("none", GpsLocation.locationStatus(true, beyond, now))
    val unknown = GpsLocation.Fix(
      latitude = -34.9011,
      longitude = -56.1645,
      timestampMs = now - 1_000L,
      provider = "network",
      accuracyM = null
    )
    assertFalse(GpsLocation.shouldWriteLocation(true, unknown, now))
    assertEquals("none", GpsLocation.locationStatus(true, unknown, now))
  }
}
