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

  /**
   * Session-scoped warm fix cache (photo burst / document session).
   *
   * P33 field evidence (12 shots, ~50 % without location seconds
   * apart): the per-shot read must survive sporadic deliveries. Two
   * defects made it flap:
   *
   * 1. An unconditional per-provider overwrite let one coarse NETWORK
   *    delivery evict the last usable fix, so the very next shot read
   *    "none" while a good fix seconds old existed.
   * 2. Freshness was judged on `Location.getTime()` alone. That stamp
   *    comes from the GPS/network stack, not the system clock: skew
   *    between the two bases silently shrinks the freshness window
   *    (a fix seconds "in the future" was rejected outright).
   *
   * The cache stamps every delivery/seed on the caller's monotonic
   * arrival clock (elapsed-realtime ms) and judges session age on that
   * stamp. The wall stamp is only a sanity bound: an hours-old
   * last-known seed is never written, and moderate future skew is
   * tolerated instead of voiding the fix. A delivery that is not
   * usable never evicts a usable cached fix; a usable newer delivery
   * replaces an older one. GPS off is enforced by the caller (it
   * simply never offers, and `shouldWriteLocation` still gates every
   * write): the cache fabricates nothing, it only retains.
   */
  class GpsSessionCache(
    /** Session age bound: a fix delivered longer ago never travels. */
    val maxAgeMs: Long = SESSION_CACHE_MAX_AGE_MS,
    /** Future wall skew tolerated as clock skew instead of stale data. */
    val futureToleranceMs: Long = FUTURE_TOLERANCE_MS
  ) {
    private data class Slot(val fix: Fix, val receivedElapsedMs: Long)

    private val slots = mutableMapOf<String, Slot>()

    /**
     * Record a live delivery for [provider]. A delivery that is not
     * usable right now never evicts a usable cached fix.
     */
    fun offer(provider: String, fix: Fix, elapsedMs: Long, wallMs: Long) {
      val usable = isCacheUsable(fix, elapsedMs, wallMs, elapsedMs)
      val prev = slots[provider]
      if (prev != null) {
        val prevUsable = isCacheUsable(prev.fix, prev.receivedElapsedMs, wallMs, elapsedMs)
        if (prevUsable && !usable) return
        if (usable && prevUsable && fix.timestampMs < prev.fix.timestampMs) return
      }
      slots[provider] = Slot(fix, elapsedMs)
    }

    /** Record a `getLastKnownLocation` seed (same retention rules). */
    fun seed(provider: String, fix: Fix, elapsedMs: Long, wallMs: Long) =
      offer(provider, fix, elapsedMs, wallMs)

    /** Freshest usable cached fix, or null when nothing qualifies. */
    fun currentFix(elapsedMs: Long, wallMs: Long): Fix? {
      return slots.values
        .filter { isCacheUsable(it.fix, it.receivedElapsedMs, wallMs, elapsedMs) }
        .maxByOrNull { it.fix.timestampMs }
        ?.fix
    }

    private fun isCacheUsable(fix: Fix, receivedElapsedMs: Long, wallMs: Long, nowElapsedMs: Long): Boolean {
      val sessionAge = nowElapsedMs - receivedElapsedMs
      if (sessionAge < 0 || sessionAge > maxAgeMs) return false
      if (fix.timestampMs > wallMs + futureToleranceMs) return false
      if (wallMs - fix.timestampMs > MAX_FIX_AGE_MS) return false
      val accuracy = fix.accuracyM
      if (fix.provider != GPS_PROVIDER) {
        if (accuracy == null) return false
        if (!accuracy.isFinite() || accuracy < 0f || accuracy > MAX_NON_GPS_ACCURACY_M) return false
      }
      return true
    }
  }

  /** Session age bound for [GpsSessionCache] (60 s of camera session). */
  const val SESSION_CACHE_MAX_AGE_MS = 60_000L

  /** Wall skew tolerated as clock skew (GPS time runs ahead of UTC). */
  const val FUTURE_TOLERANCE_MS = 60_000L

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
