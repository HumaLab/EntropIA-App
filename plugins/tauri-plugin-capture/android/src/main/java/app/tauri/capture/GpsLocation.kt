package app.tauri.capture

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * T4 S2 pure GPS decision logic (JVM-testable, no Android imports).
 *
 * Precise location only, via `LocationManager` (GPS + NETWORK providers,
 * never Play services). The freshest fix not older than [MAX_FIX_AGE_MS]
 * wins; otherwise the capture goes out without location and never blocks.
 * GPS off always strips location (previous behavior, pinned by test).
 */
object GpsLocation {
  /** Freshest fix must be this recent (2 minutes, per S2). */
  const val MAX_FIX_AGE_MS = 120_000L

  /** Non-GPS providers only count when this accurate (precise fix). */
  const val MAX_NON_GPS_ACCURACY_M = 50f

  /** `LocationManager.GPS_PROVIDER` value (no Android import in pure logic). */
  const val GPS_PROVIDER = "gps"

  const val LOCATION_WRITTEN = "written"
  const val LOCATION_NONE = "none"

  /**
   * R6 S6 coordinate transport: a page without a fix travels as
   * `Double.NaN` in the `latitudes`/`longitudes` double-array extras
   * (NaN never crosses JSON: the plugin maps it to null, and the UI
   * treats it as no fix). GPS off always yields no fix.
   */
  val NO_FIX_COORD = Double.NaN

  /** Nullable fix component to the double-array transport value. */
  fun coordOrNaN(value: Double?): Double = value ?: NO_FIX_COORD

  /** True when a transported coordinate is a real fix (not the sentinel). */
  fun isFixCoord(value: Double): Boolean = !value.isNaN()

  data class Fix(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double? = null,
    val timestampMs: Long,
    val provider: String = GPS_PROVIDER,
    /** Horizontal accuracy in meters, null when unknown. */
    val accuracyM: Float? = null
  )

  /** True when [fixTimeMs] is in the past and at most 2 minutes old. */
  fun isFresh(nowMs: Long, fixTimeMs: Long): Boolean {
    val age = nowMs - fixTimeMs
    return age >= 0 && age <= MAX_FIX_AGE_MS
  }

  /**
   * Accept/reject for precise location: fresh AND (GPS provider, or any
   * other provider with accuracy ≤ [MAX_NON_GPS_ACCURACY_M]). Unknown
   * accuracy on a non-GPS provider is rejected.
   */
  fun isUsableFix(fix: Fix, nowMs: Long): Boolean {
    if (!isFresh(nowMs, fix.timestampMs)) return false
    if (fix.provider == GPS_PROVIDER) return true
    val accuracy = fix.accuracyM ?: return false
    return accuracy.isFinite() && accuracy >= 0f && accuracy <= MAX_NON_GPS_ACCURACY_M
  }

  /** Freshest fresh fix, or null when none is usable. */
  fun chooseFix(nowMs: Long, fixes: List<Fix?>): Fix? {
    return fixes
      .filterNotNull()
      .filter { isFresh(nowMs, it.timestampMs) }
      .maxByOrNull { it.timestampMs }
  }

  /** Freshest *usable* (precise) fix, or null when none qualifies. */
  fun chooseUsableFix(nowMs: Long, fixes: List<Fix?>): Fix? {
    return fixes
      .filterNotNull()
      .filter { isUsableFix(it, nowMs) }
      .maxByOrNull { it.timestampMs }
  }

  /** Native gate (R1-GPS-BACKEND-BYPASS): collect only when the frontend
   * asks AND the native switch (confirm dialog) is on AND FINE is granted. */
  fun effectiveGps(requested: Boolean, nativeEnabled: Boolean, fineGranted: Boolean): Boolean {
    return requested && nativeEnabled && fineGranted
  }

  /**
   * Whether the capture should carry location: GPS on AND a fresh, precise
   * fix. GPS off (default) never writes, and any location present is stripped.
   */
  fun shouldWriteLocation(gpsEnabled: Boolean, fix: Fix?, nowMs: Long): Boolean {
    if (!gpsEnabled) return false
    if (fix == null) return false
    return isUsableFix(fix, nowMs)
  }

  /** Per-capture report for the UI (`written` | `none`). */
  fun locationStatus(gpsEnabled: Boolean, fix: Fix?, nowMs: Long): String {
    return if (shouldWriteLocation(gpsEnabled, fix, nowMs)) LOCATION_WRITTEN else LOCATION_NONE
  }

  /**
   * Edited versions follow the same rule: with GPS on they keep the
   * original's location; with GPS off they carry none.
   */
  fun shouldKeepLocationForEdit(gpsEnabled: Boolean): Boolean = gpsEnabled

  /** `YYYY:MM:DD` in UTC for `TAG_GPS_DATESTAMP`. */
  fun formatGpsDateStamp(timeMs: Long): String {
    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
    cal.timeInMillis = timeMs
    return String.format(
      Locale.US, "%04d:%02d:%02d",
      cal.get(Calendar.YEAR),
      cal.get(Calendar.MONTH) + 1,
      cal.get(Calendar.DAY_OF_MONTH)
    )
  }

  /** `H/1,M/1,S/1` in UTC for `TAG_GPS_TIMESTAMP`. */
  fun formatGpsTimestamp(timeMs: Long): String {
    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
    cal.timeInMillis = timeMs
    return String.format(
      Locale.US, "%d/1,%d/1,%d/1",
      cal.get(Calendar.HOUR_OF_DAY),
      cal.get(Calendar.MINUTE),
      cal.get(Calendar.SECOND)
    )
  }
}
