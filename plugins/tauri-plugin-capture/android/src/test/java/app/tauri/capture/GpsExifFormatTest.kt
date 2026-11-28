package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.Pattern

/**
 * T15 P1 native defect: every GPS write logged
 * `W/ExifInterface: Invalid value for GPSTimeStamp : 4/1,30/1,42/1`
 * (logcat-1128 line 105579, app pid 27051), so the GPS time was lost.
 *
 * Root cause: `GpsLocation.formatGpsTimestamp` emitted the already
 * rationalized `H/1,M/1,S/1` form, but androidx.exifinterface 1.3.7
 * `setAttribute` only accepts `HH:mm:ss` for TAG_GPS_TIMESTAMP (its
 * `GPS_TIMESTAMP_PATTERN` is `^(\d{2}):(\d{2}):(\d{2})$`, verified from
 * the AAR bytecode) and normalizes to `H/1,M/1,S/1` itself via
 * `Integer.parseInt` on each group. Anything else is dropped with the
 * warning above. RED: the old output fails every pattern assertion here.
 */
class GpsExifFormatTest {

  /**
   * androidx.exifinterface:exifinterface:1.3.7 GPS_TIMESTAMP_PATTERN
   * (static initializer of ExifInterface, checked against the AAR in
   * the Gradle cache). `setGpsInfo` feeds this pattern the `HH:mm:ss`
   * half of its `yyyy:MM:dd HH:mm:ss` format, so the same shape is the
   * only accepted input.
   */
  private val GPS_TIMESTAMP_PATTERN = Pattern.compile("^(\\d{2}):(\\d{2}):(\\d{2})$")

  private fun assertAcceptedAsGpsTimestamp(value: String) {
    val matcher = GPS_TIMESTAMP_PATTERN.matcher(value)
    assertTrue("must match ExifInterface GPS_TIMESTAMP_PATTERN: $value", matcher.find())
    // What setAttribute stores after its own normalization
    // (`group(i)` parsed as int, then `/1`): the rational EXIF form.
    val stored = "${matcher.group(1).toInt()}/1," +
      "${matcher.group(2).toInt()}/1,${matcher.group(3).toInt()}/1"
    assertTrue("stored rational form keeps three components: $stored", stored.contains("/1"))
  }

  @Test
  fun `every daytime output matches the ExifInterface GPS pattern`() {
    // Hourly sweep over a full UTC day (2026-11-24) plus the exact
    // logcat-1128 capture (04:30:42 UTC): none may use the old
    // `H/1,M/1,S/1` shape.
    val midnightMs = 1795478400000L
    for (hour in 0..23) {
      val value = GpsLocation.formatGpsTimestamp(midnightMs + hour * 3_600_000L)
      assertAcceptedAsGpsTimestamp(value)
    }
    assertAcceptedAsGpsTimestamp(GpsLocation.formatGpsTimestamp(1795840242000L))
  }

  @Test
  fun `midnight normalizes to the zero rational form`() {
    val value = GpsLocation.formatGpsTimestamp(1795478400000L)
    assertEquals("00:00:00", value)
    val matcher = GPS_TIMESTAMP_PATTERN.matcher(value)
    assertTrue(matcher.find())
    assertEquals(
      "0/1,0/1,0/1",
      "${matcher.group(1).toInt()}/1,${matcher.group(2).toInt()}/1,${matcher.group(3).toInt()}/1"
    )
  }

  @Test
  fun `end of day normalizes to the max rational form`() {
    val value = GpsLocation.formatGpsTimestamp(1795564799000L)
    assertEquals("23:59:59", value)
    val matcher = GPS_TIMESTAMP_PATTERN.matcher(value)
    assertTrue(matcher.find())
    assertEquals(
      "23/1,59/1,59/1",
      "${matcher.group(1).toInt()}/1,${matcher.group(2).toInt()}/1,${matcher.group(3).toInt()}/1"
    )
  }

  @Test
  fun `single digit capture restores the exact logcat rational value`() {
    // The rejected logcat value `4/1,30/1,42/1` is exactly what
    // ExifInterface itself stores for an accepted `04:30:42`.
    val value = GpsLocation.formatGpsTimestamp(1795840242000L)
    assertEquals("04:30:42", value)
    val matcher = GPS_TIMESTAMP_PATTERN.matcher(value)
    assertTrue(matcher.find())
    assertEquals(
      "4/1,30/1,42/1",
      "${matcher.group(1).toInt()}/1,${matcher.group(2).toInt()}/1,${matcher.group(3).toInt()}/1"
    )
  }
}
