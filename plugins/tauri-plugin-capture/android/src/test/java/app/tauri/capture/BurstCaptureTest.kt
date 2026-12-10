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
  fun deleteSpeaksAppLanguage() {
    // R14 S7 in-camera delete: next to the thumbnail, visible only
    // with at least one shot.
    assertEquals("Eliminar última", BurstCapture.deleteDescription("es"))
    assertEquals("Delete last", BurstCapture.deleteDescription("en"))
  }

  @Test
  fun deleteShowsOnlyWithShotsAndNoCaptureInFlight() {
    // R14 S7: hidden at 0; while a shot is still being written the
    // delete stays disabled so it can never race the save.
    assertTrue(BurstCapture.deleteEnabled(count = 1, busy = false))
    assertTrue(BurstCapture.deleteEnabled(count = 2, busy = false))
    assertFalse(BurstCapture.deleteEnabled(count = 0, busy = false))
    assertFalse(BurstCapture.deleteEnabled(count = 1, busy = true))
  }

  @Test
  fun removeLastDropsOnlyTheLastShotInLockstep() {
    // R14 S7: every parallel list shrinks by its own last entry;
    // earlier shots are untouched and no store is ever called here.
    val paths = mutableListOf("/a.jpg", "/b.jpg")
    val locations = mutableListOf("written", "none")
    val lats = mutableListOf(1.0, Double.NaN)
    val lons = mutableListOf(2.0, Double.NaN)
    val takenAt = mutableListOf(1000L, 2000L)
    val accuracies = mutableListOf(30.0, Double.NaN)
    assertEquals("/b.jpg", BurstCapture.removeLastShot(paths, locations, lats, lons, takenAt, accuracies))
    assertEquals(listOf("/a.jpg"), paths)
    assertEquals(listOf("written"), locations)
    assertEquals(listOf(1.0), lats)
    assertEquals(listOf(2.0), lons)
    assertEquals(listOf(1000L), takenAt)
    assertEquals(listOf(30.0), accuracies)
  }

  @Test
  fun removeLastAtZeroIsANoOp() {
    // R14 S7: deleting with no shots removes nothing and reports null.
    val paths = mutableListOf<String>()
    val locations = mutableListOf<String>()
    val lats = mutableListOf<Double>()
    val lons = mutableListOf<Double>()
    val takenAt = mutableListOf<Long>()
    val accuracies = mutableListOf<Double>()
    assertNull(BurstCapture.removeLastShot(paths, locations, lats, lons, takenAt, accuracies))
    assertTrue(paths.isEmpty())
    assertTrue(locations.isEmpty())
    assertTrue(lats.isEmpty())
    assertTrue(lons.isEmpty())
    assertTrue(takenAt.isEmpty())
    assertTrue(accuracies.isEmpty())
  }

  @Test
  fun modeSpeaksAppLanguage() {
    // I7 S12/S13 top bar: mode pill per session kind (`es`/`en`).
    assertEquals("DOCUMENTO", BurstCapture.modeLabel("es", photo = false))
    assertEquals("FOTO", BurstCapture.modeLabel("es", photo = true))
    assertEquals("DOCUMENT", BurstCapture.modeLabel("en", photo = false))
    assertEquals("PHOTO", BurstCapture.modeLabel("en", photo = true))
  }

  @Test
  fun destinationNamesTheBatch() {
    // I7 S12 top bar: «va a {lote}» when the batch reaches the activity.
    assertEquals("va a AGN 1912", BurstCapture.destinationLabel("es", "AGN 1912"))
    assertEquals("to AGN 1912", BurstCapture.destinationLabel("en", "AGN 1912"))
    assertNull(BurstCapture.destinationLabel("es", null))
    assertNull(BurstCapture.destinationLabel("es", "  "))
  }

  @Test
  fun armedDeleteCountsDown() {
    // I7 S10/S12 armed pill: question + visible remaining seconds.
    assertEquals("¿Eliminar la última toma? (5 s)", BurstCapture.armedDeleteLabel("es", 5))
    assertEquals("¿Eliminar la última toma? (1 s)", BurstCapture.armedDeleteLabel("es", 1))
    assertEquals("Delete the last shot? (5 s)", BurstCapture.armedDeleteLabel("en", 5))
  }

  @Test
  fun confirmDeleteIsExplicit() {
    // I7 S10 armed pill action (no emoji/text-glyph ambiguity).
    assertEquals("Sí, eliminar", BurstCapture.confirmDeleteLabel("es"))
    assertEquals("Yes, delete", BurstCapture.confirmDeleteLabel("en"))
  }

  @Test
  fun gpsDialogSpeaksAppLanguage() {
    // I8 (a): the GPS confirm dialog follows the app language, never
    // the device locale when the web layer passes `lang`.
    assertEquals(
      "¿Guardar la ubicación precisa en las fotos y documentos?",
      BurstCapture.gpsConfirmMessage("es")
    )
    assertEquals(
      "Save the precise location in photos and documents?",
      BurstCapture.gpsConfirmMessage("en")
    )
    assertEquals("Permitir", BurstCapture.gpsConfirmAllow("es"))
    assertEquals("Allow", BurstCapture.gpsConfirmAllow("en"))
    assertEquals("Ahora no", BurstCapture.gpsConfirmLater("es"))
    assertEquals("Not now", BurstCapture.gpsConfirmLater("en"))
  }

  @Test
  fun batchNameNormalizesBlankToNull() {
    // I8 (c): the camera intent extra carries the trimmed batch name;
    // blank means "no destination" and the top bar shows only the
    // mode pill.
    assertEquals("AGN 1912", BurstCapture.normalizeBatchName("  AGN 1912  "))
    assertNull(BurstCapture.normalizeBatchName(null))
    assertNull(BurstCapture.normalizeBatchName(""))
    assertNull(BurstCapture.normalizeBatchName("   "))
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
  fun alignPreservesApproximateStatus() {
    // S6 coarse fallback: an "approximate" per-shot report survives
    // the alignment (it used to collapse to "none", hiding the
    // milder banner behind the «sin señal» one).
    val aligned = BurstCapture.alignResults(
      rawPaths = listOf("/a.jpg", "/b.jpg", "/c.jpg"),
      reportedLocations = listOf("written", "approximate", "bogus"),
      latitudes = doubleArrayOf(1.0, 2.0, Double.NaN),
      longitudes = doubleArrayOf(3.0, 4.0, Double.NaN),
      kept = listOf(true, true, true)
    )
    assertEquals(listOf("written", "approximate", "none"), aligned.locations)
  }

  @Test
  fun alignAccuraciesDropsFilteredShotsAndNullsUnknown() {
    // Per-shot horizontal accuracies (m) parallel to `paths`: NaN
    // (no fix) reads null, like the lat/lon alignment; filtered-out
    // shots drop their entries by index.
    val aligned = BurstCapture.alignAccuracies(
      rawAccuracies = doubleArrayOf(30.0, Double.NaN, 200.4),
      kept = listOf(true, false, true)
    )
    assertEquals(listOf(30.0, 200.4), aligned)
  }

  @Test
  fun alignAccuraciesWithoutArrayYieldsNulls() {
    // Older activities omit the extra: every shot reads null (no
    // accuracy fabricated) and the caller falls back to status-only.
    assertEquals(listOf(null, null), BurstCapture.alignAccuracies(null, listOf(true, true)))
    assertEquals(
      listOf(null, null),
      BurstCapture.alignAccuracies(doubleArrayOf(30.0), listOf(true, true))
    )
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
