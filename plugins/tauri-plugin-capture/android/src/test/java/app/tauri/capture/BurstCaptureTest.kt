package app.tauri.capture

import org.junit.Assert.*
import org.junit.Test

/**
 * R11 S11 photo burst: the camera stays open and each shutter press
 * saves one photo; «Listo» returns every shot. RED: `BurstCapture`
 * does not exist yet.
 */
class BurstCaptureTest {
  @Test
  fun shutterSpeaksAppLanguage() {
    assertEquals("Sacar foto", BurstCapture.shutterDescription("es"))
    assertEquals("Take photo", BurstCapture.shutterDescription("en"))
  }

  @Test
  fun doneCarriesShotCount() {
    assertEquals("Listo (2)", BurstCapture.doneDescription("es", 2))
    assertEquals("Done (2)", BurstCapture.doneDescription("en", 2))
    assertEquals("Listo (0)", BurstCapture.doneDescription("es", 0))
  }

  @Test
  fun closeSpeaksAppLanguage() {
    assertEquals("Cerrar", BurstCapture.closeDescription("es"))
    assertEquals("Close", BurstCapture.closeDescription("en"))
  }

  @Test
  fun doneNeedsAtLeastOneShotAndNoCaptureInFlight() {
    assertTrue(BurstCapture.doneEnabled(count = 1, busy = false))
    assertFalse(BurstCapture.doneEnabled(count = 0, busy = false))
    assertFalse(BurstCapture.doneEnabled(count = 3, busy = true))
  }

  @Test
  fun sessionFileNamePadsIndex() {
    assertEquals(
      "photo-20240101-120000-003.jpg",
      BurstCapture.sessionFileName("photo", "20240101-120000", 3)
    )
    assertEquals(
      "doc-20240101-120000-001.jpg",
      BurstCapture.sessionFileName("doc", "20240101-120000", 1)
    )
  }

  @Test
  fun alignKeepsOnlyExistingFilesWithTheirOwnReports() {
    val raw = listOf("/a.jpg", "/b.jpg", "/c.jpg")
    val reported = listOf("written", "none", "written")
    val lats = doubleArrayOf(1.0, Double.NaN, 3.0)
    val lons = doubleArrayOf(2.0, Double.NaN, 4.0)
    val aligned = BurstCapture.alignResults(
      rawPaths = raw,
      reportedLocations = reported,
      latitudes = lats,
      longitudes = lons,
      kept = listOf(true, false, true)
    )
    assertEquals(listOf("/a.jpg", "/c.jpg"), aligned.paths)
    assertEquals(listOf("written", "written"), aligned.locations)
    assertEquals(listOf(1.0, 3.0), aligned.latitudes)
    assertEquals(listOf(2.0, 4.0), aligned.longitudes)
  }

  @Test
  fun alignTakenAtDropsFilteredShots() {
    // S6 provenance: every surviving shot carries its own capture
    // time; filtered-out files drop their own entries by index.
    val aligned = BurstCapture.alignTakenAt(
      rawTakenAt = longArrayOf(1000L, 2000L, 3000L),
      kept = listOf(true, false, true)
    )
    assertEquals(listOf(1000L, 3000L), aligned)
  }

  @Test
  fun alignTakenAtWithoutArrayYieldsNulls() {
    // Older natives omit the extra: every shot reads null (no fix
    // time fabricated) and the caller falls back to the return time.
    val aligned = BurstCapture.alignTakenAt(
      rawTakenAt = null,
      kept = listOf(true, true)
    )
    assertEquals(listOf(null, null), aligned)
  }

  @Test
  fun alignFallsBackToNoneWithoutReports() {
    val aligned = BurstCapture.alignResults(
      rawPaths = listOf("/a.jpg"),
      reportedLocations = emptyList(),
      latitudes = null,
      longitudes = null,
      kept = listOf(true)
    )
    assertEquals(listOf("/a.jpg"), aligned.paths)
    assertEquals(listOf("none"), aligned.locations)
    assertEquals(listOf(null), aligned.latitudes)
    assertEquals(listOf(null), aligned.longitudes)
  }
}
