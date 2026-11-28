package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T15 P1 rotation defect (S6-S7): rotating mid-burst recreates
 * `CameraXCaptureActivity` (no `configChanges`, no `onSaveInstanceState`)
 * and the memory-only session is lost while its files stay orphaned.
 *
 * The activity now persists the session through `onSaveInstanceState`
 * and restores it on recreation without deleting already-captured
 * shots. The (de)serialization itself is pure so these tests pin it:
 * round trip, NaN accuracy/coordinate preservation, prefix
 * normalization, and rejection of every corrupt shape (which restores
 * as a fresh session instead of misaligning per-shot reports). RED:
 * `CaptureSessionState` does not exist yet.
 */
class CaptureSessionStateTest {

  private fun fullState(): CaptureSessionState {
    return CaptureSessionState(
      sessionDirPath = "/files/photos/session-1",
      filePrefix = BurstCapture.PHOTO_PREFIX,
      paths = listOf("/files/photos/session-1/a.jpg", "/files/photos/session-1/b.jpg"),
      locations = listOf(GpsLocation.LOCATION_WRITTEN, GpsLocation.LOCATION_NONE),
      latitudes = listOf(-34.9011, Double.NaN),
      longitudes = listOf(-56.1645, Double.NaN),
      takenAt = listOf(1795840242000L, 1795840245000L),
      accuracies = listOf(12.5, Double.NaN),
      gpsEnabled = true,
      appLang = "es"
    )
  }

  @Test
  fun `round trip preserves every session field`() {
    val restored = CaptureSessionState.fromMap(fullState().toMap())
    assertEquals(fullState(), restored)
  }

  @Test
  fun `round trip preserves NaN coordinates and accuracies`() {
    val restored = CaptureSessionState.fromMap(fullState().toMap())!!
    assertTrue(restored.latitudes[1].isNaN())
    assertTrue(restored.longitudes[1].isNaN())
    assertTrue(restored.accuracies[1].isNaN())
    assertEquals(-34.9011, restored.latitudes[0], 0.0)
    assertEquals(12.5, restored.accuracies[0], 0.0)
  }

  @Test
  fun `empty session round trips`() {
    val empty = CaptureSessionState(
      sessionDirPath = "/files/photos/session-2",
      filePrefix = BurstCapture.DOCUMENT_PREFIX,
      paths = emptyList(),
      locations = emptyList(),
      latitudes = emptyList(),
      longitudes = emptyList(),
      takenAt = emptyList(),
      accuracies = emptyList(),
      gpsEnabled = false,
      appLang = null
    )
    assertEquals(empty, CaptureSessionState.fromMap(empty.toMap()))
  }

  @Test
  fun `unknown prefix normalizes to documents like the activity does`() {
    val restored = CaptureSessionState.fromMap(fullState().copy(filePrefix = "weird").toMap())
    assertEquals(BurstCapture.DOCUMENT_PREFIX, restored?.filePrefix)
    val missing = fullState().toMap().toMutableMap()
    missing.remove(CaptureSessionState.KEY_PREFIX)
    assertEquals(BurstCapture.DOCUMENT_PREFIX, CaptureSessionState.fromMap(missing)?.filePrefix)
  }

  @Test
  fun `null language survives the round trip`() {
    val restored = CaptureSessionState.fromMap(fullState().copy(appLang = null).toMap())
    assertNull(restored?.appLang)
  }

  @Test
  fun `missing or blank session dir is rejected`() {
    val missing = fullState().toMap().toMutableMap()
    missing.remove(CaptureSessionState.KEY_DIR)
    assertNull(CaptureSessionState.fromMap(missing))
    val blank = fullState().toMap().toMutableMap()
    blank[CaptureSessionState.KEY_DIR] = "  "
    assertNull(CaptureSessionState.fromMap(blank))
    assertNull(CaptureSessionState.fromMap(emptyMap()))
  }

  @Test
  fun `mismatched parallel arrays are rejected`() {
    val shortLocations = fullState().toMap().toMutableMap()
    shortLocations[CaptureSessionState.KEY_LOCATIONS] =
      arrayListOf(GpsLocation.LOCATION_WRITTEN)
    assertNull(CaptureSessionState.fromMap(shortLocations))
    val shortTakenAt = fullState().toMap().toMutableMap()
    shortTakenAt[CaptureSessionState.KEY_TAKEN_AT] = longArrayOf(1795840242000L)
    assertNull(CaptureSessionState.fromMap(shortTakenAt))
  }

  @Test
  fun `wrong value types are rejected`() {
    val pathsAsString = fullState().toMap().toMutableMap()
    pathsAsString[CaptureSessionState.KEY_PATHS] = "/files/photos/session-1/a.jpg"
    assertNull(CaptureSessionState.fromMap(pathsAsString))
    val latsAsStrings = fullState().toMap().toMutableMap()
    latsAsStrings[CaptureSessionState.KEY_LATITUDES] = arrayListOf("-34.9011")
    assertNull(CaptureSessionState.fromMap(latsAsStrings))
    val gpsAsString = fullState().toMap().toMutableMap()
    gpsAsString[CaptureSessionState.KEY_GPS] = "true"
    assertNull(CaptureSessionState.fromMap(gpsAsString))
  }

  @Test
  fun `non string entries in string lists are rejected`() {
    val mixed = fullState().toMap().toMutableMap()
    mixed[CaptureSessionState.KEY_PATHS] =
      arrayListOf("/files/photos/session-1/a.jpg", 42)
    assertNull(CaptureSessionState.fromMap(mixed))
  }
}
