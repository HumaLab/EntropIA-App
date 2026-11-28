package app.tauri.capture

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * T4 S2 pure GPS decision logic (JVM-testable, no Android imports).
 *
 * Precise-first with an honest coarse fallback, via `LocationManager`
 * (GPS + NETWORK + FUSED on API 31+, never Play services). The freshest
 * precise fix not older than [MAX_FIX_AGE_MS] wins; when none exists the
 * freshest fix with accuracy up to [MAX_COARSE_ACCURACY_M] is recorded
 * with its accuracy instead of dropped. Only when no fix at all
 * qualifies does the capture go out without location, never blocking.
 * GPS off always strips location (previous behavior, pinned by test).
 */
object GpsLocation {
  /** Freshest fix must be this recent (2 minutes, per S2). */
  const val MAX_FIX_AGE_MS = 120_000L

  /** Non-GPS providers only count as precise when this accurate. */
  const val MAX_NON_GPS_ACCURACY_M = 50f

  /**
   * Coarse fallback cap (S6): a non-GPS fix less accurate than the
   * precise bound but within this cap is an honest approximate write —
   * recorded with its accuracy, never mistaken for precise. Indoors only
   * NETWORK/coarse fixes arrive (accuracy in the hundreds of meters)
   * while GPS cold-start never fixes: dropping them all is what kept
   * every shot at "none" with the switch on.
   */
  const val MAX_COARSE_ACCURACY_M = 500f

  /** `LocationManager.GPS_PROVIDER` value (no Android import in pure logic). */
  const val GPS_PROVIDER = "gps"

  /**
   * `LocationManager.FUSED_PROVIDER` value (AOSP, API 31+). Accuracy-gated
   * like any non-GPS provider: precise at <= 50 m, approximate up to
   * 500 m. Referenced by value (never the framework constant) so the
   * pure logic compiles against any SDK; the activity only requests it
   * on API 31+ when the provider exists.
   */
  const val FUSED_PROVIDER = "fused"

  const val LOCATION_WRITTEN = "written"
  const val LOCATION_APPROXIMATE = "approximate"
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
    val accuracyM: Float? = null,
    /**
     * Skew-free stamp from `Location.getElapsedRealtimeNanos()` (same
     * monotonic base as `SystemClock.elapsedRealtimeNanos()`), null when
     * unknown (e.g. older callers that only carry `getTime()`). When
     * present and the caller supplies the matching `nowElapsedNanos`,
     * age is measured on this clock instead of the wall clock, so a GPS
     * stack running ahead of UTC never voids the fix.
     */
    val elapsedRealtimeNanos: Long? = null
  )

  /**
   * Wall age of [fix] (`nowMs - timestampMs`); negative when the GPS
   * stack runs ahead of the wall clock (Samsung S22 field evidence:
   * `wallAgeMs=-174`/`-136` rejected as `none`).
   */
  fun fixWallAgeMs(nowMs: Long, fix: Fix): Long = nowMs - fix.timestampMs

  /**
   * Age of [fix] in milliseconds, preferring the skew-free elapsed
   * clock when both stamps are available, else the wall clock. The
   * elapsed base is shared between `Location` and `SystemClock`, so it
   * never drifts with GPS-vs-UTC skew.
   */
  fun fixAgeMs(nowMs: Long, fix: Fix, nowElapsedNanos: Long? = null): Long {
    val fixElapsed = fix.elapsedRealtimeNanos
    if (fixElapsed != null && nowElapsedNanos != null) {
      return (nowElapsedNanos - fixElapsed) / 1_000_000L
    }
    return nowMs - fix.timestampMs
  }

  /**
   * True when [fixTimeMs] is at most [MAX_FIX_AGE_MS] old, tolerating a
   * future skew up to [FUTURE_TOLERANCE_MS] (same bound the session
   * cache already applies): the GPS stack runs ahead of the wall clock
   * on Samsung hardware, and such fixes are skew, not stale. More than
   * 60 s in the future stays rejected.
   */
  fun isFresh(nowMs: Long, fixTimeMs: Long): Boolean {
    val age = nowMs - fixTimeMs
    return age >= -FUTURE_TOLERANCE_MS && age <= MAX_FIX_AGE_MS
  }

  /** Elapsed-preferring freshness of [fix] (same bounds as above). */
  fun isFresh(nowMs: Long, fix: Fix, nowElapsedNanos: Long? = null): Boolean {
    val age = fixAgeMs(nowMs, fix, nowElapsedNanos)
    return age >= -FUTURE_TOLERANCE_MS && age <= MAX_FIX_AGE_MS
  }

  /**
   * Honesty tier of a fix (S6, never fabricated): PRECISE travels as
   * `written`, COARSE as `approximate` with its recorded accuracy,
   * UNUSABLE as `none`. GPS-provider fixes are always precise; any other
   * provider (NETWORK, FUSED, ...) needs known accuracy: precise at
   * <= [MAX_NON_GPS_ACCURACY_M], approximate up to
   * [MAX_COARSE_ACCURACY_M]. Unknown, non-finite, negative, stale or
   * beyond-tolerance future stamps are unusable. A moderate future
   * skew (within [FUTURE_TOLERANCE_MS]) is clock skew, not staleness;
   * when both elapsed stamps are known the skew-free elapsed age wins
   * over the wall clock. Accuracy rules are unchanged.
   */
  enum class FixTier { PRECISE, COARSE, UNUSABLE }

  /** Tier of [fix] against the wall clock [nowMs]. */
  fun fixTier(fix: Fix, nowMs: Long, nowElapsedNanos: Long? = null): FixTier {
    if (!isFresh(nowMs, fix, nowElapsedNanos)) return FixTier.UNUSABLE
    if (fix.provider == GPS_PROVIDER) return FixTier.PRECISE
    val accuracy = fix.accuracyM ?: return FixTier.UNUSABLE
    if (!accuracy.isFinite() || accuracy < 0f) return FixTier.UNUSABLE
    return when {
      accuracy <= MAX_NON_GPS_ACCURACY_M -> FixTier.PRECISE
      accuracy <= MAX_COARSE_ACCURACY_M -> FixTier.COARSE
      else -> FixTier.UNUSABLE
    }
  }

  /**
   * Accept/reject for precise location: fresh AND (GPS provider, or any
   * other provider with accuracy ≤ [MAX_NON_GPS_ACCURACY_M]). Unknown
   * accuracy on a non-GPS provider is rejected.
   */
  fun isUsableFix(fix: Fix, nowMs: Long, nowElapsedNanos: Long? = null): Boolean {
    if (!isFresh(nowMs, fix, nowElapsedNanos)) return false
    if (fix.provider == GPS_PROVIDER) return true
    val accuracy = fix.accuracyM ?: return false
    return accuracy.isFinite() && accuracy >= 0f && accuracy <= MAX_NON_GPS_ACCURACY_M
  }

  /** Freshest fresh fix, or null when none is usable. */
  fun chooseFix(nowMs: Long, fixes: List<Fix?>, nowElapsedNanos: Long? = null): Fix? {
    return fixes
      .filterNotNull()
      .filter { isFresh(nowMs, it, nowElapsedNanos) }
      .maxByOrNull { it.timestampMs }
  }

  /** Freshest *usable* (precise) fix, or null when none qualifies. */
  fun chooseUsableFix(nowMs: Long, fixes: List<Fix?>, nowElapsedNanos: Long? = null): Fix? {
    return fixes
      .filterNotNull()
      .filter { isUsableFix(it, nowMs, nowElapsedNanos) }
      .maxByOrNull { it.timestampMs }
  }

  /**
   * Precise-first best fix (S6): the freshest precise fix when one
   * exists, else the freshest coarse fix within
   * [MAX_COARSE_ACCURACY_M], else null. Never invents: null means the
   * shot honestly travels without location.
   */
  fun chooseBestFix(nowMs: Long, fixes: List<Fix?>, nowElapsedNanos: Long? = null): Fix? {
    val fresh = fixes.filterNotNull().filter { isFresh(nowMs, it, nowElapsedNanos) }
    return fresh.filter { fixTier(it, nowMs, nowElapsedNanos) == FixTier.PRECISE }.maxByOrNull { it.timestampMs }
      ?: fresh.filter { fixTier(it, nowMs, nowElapsedNanos) == FixTier.COARSE }.maxByOrNull { it.timestampMs }
  }

  /** Native gate (R1-GPS-BACKEND-BYPASS): collect only when the frontend
   * asks AND the native switch (confirm dialog) is on AND FINE is granted. */
  fun effectiveGps(requested: Boolean, nativeEnabled: Boolean, fineGranted: Boolean): Boolean {
    return requested && nativeEnabled && fineGranted
  }

  /**
   * Whether the capture should carry location: GPS on AND a fresh fix
   * that is precise or an honest coarse fallback (recorded with its
   * accuracy). GPS off (default) never writes, and any location present
   * is stripped.
   */
  fun shouldWriteLocation(gpsEnabled: Boolean, fix: Fix?, nowMs: Long, nowElapsedNanos: Long? = null): Boolean {
    if (!gpsEnabled) return false
    if (fix == null) return false
    return fixTier(fix, nowMs, nowElapsedNanos) != FixTier.UNUSABLE
  }

  /**
   * Per-capture report for the UI (`written` precise | `approximate`
   * coarse with recorded accuracy | `none`). Downstream forwarders that
   * only know `written`/`none` collapse `approximate` to `none` (same
   * banner as today) until they learn the third state: never a precise
   * claim, never a fabricated fix.
   */
  fun locationStatus(gpsEnabled: Boolean, fix: Fix?, nowMs: Long, nowElapsedNanos: Long? = null): String {
    if (!gpsEnabled || fix == null) return LOCATION_NONE
    return when (fixTier(fix, nowMs, nowElapsedNanos)) {
      FixTier.PRECISE -> LOCATION_WRITTEN
      FixTier.COARSE -> LOCATION_APPROXIMATE
      FixTier.UNUSABLE -> LOCATION_NONE
    }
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
   *
   * S6 coarse fallback: slots keep the best tier per provider. A precise
   * cached fix is never evicted by a coarse delivery (precise-first);
   * a precise delivery always replaces a coarse one; within the same
   * tier the newer stamp wins. Unusable deliveries (beyond the coarse
   * cap, unknown accuracy, stale) are never stored and never evict.
   * Reads return the freshest precise fix, else the freshest coarse one.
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
     * usable right now never evicts a usable cached fix; a coarser tier
     * never evicts a more precise one.
     */
    fun offer(provider: String, fix: Fix, elapsedMs: Long, wallMs: Long) {
      val tier = cacheTier(fix, elapsedMs, wallMs, elapsedMs)
      if (tier == FixTier.UNUSABLE) return
      val prev = slots[provider]
      if (prev != null) {
        val prevTier = cacheTier(prev.fix, prev.receivedElapsedMs, wallMs, elapsedMs)
        // Ordinal order is PRECISE < COARSE < UNUSABLE: a coarser tier
        // never evicts a more precise one; within a tier newer wins.
        if (tier > prevTier) return
        if (tier == prevTier && fix.timestampMs < prev.fix.timestampMs) return
      }
      slots[provider] = Slot(fix, elapsedMs)
    }

    /** Record a `getLastKnownLocation` seed (same retention rules). */
    fun seed(provider: String, fix: Fix, elapsedMs: Long, wallMs: Long) =
      offer(provider, fix, elapsedMs, wallMs)

    /**
     * Precise-first best cached fix: the freshest precise one when any
     * qualifies, else the freshest coarse one within the cap, else null.
     */
    fun currentFix(elapsedMs: Long, wallMs: Long): Fix? {
      val ok = slots.values.filter { isCacheUsable(it.fix, it.receivedElapsedMs, wallMs, elapsedMs) }
      return ok.filter { cacheTier(it.fix, it.receivedElapsedMs, wallMs, elapsedMs) == FixTier.PRECISE }
        .maxByOrNull { it.fix.timestampMs }?.fix
        ?: ok.filter { cacheTier(it.fix, it.receivedElapsedMs, wallMs, elapsedMs) == FixTier.COARSE }
        .maxByOrNull { it.fix.timestampMs }?.fix
    }

    private fun isCacheUsable(fix: Fix, receivedElapsedMs: Long, wallMs: Long, nowElapsedMs: Long): Boolean =
      cacheTier(fix, receivedElapsedMs, wallMs, nowElapsedMs) != FixTier.UNUSABLE

    /**
     * Tier of a cached fix: session age on the monotonic arrival clock,
     * wall stamp only as a sanity bound, accuracy tier precise/coarse.
     */
    private fun cacheTier(fix: Fix, receivedElapsedMs: Long, wallMs: Long, nowElapsedMs: Long): FixTier {
      val sessionAge = nowElapsedMs - receivedElapsedMs
      if (sessionAge < 0 || sessionAge > maxAgeMs) return FixTier.UNUSABLE
      if (fix.timestampMs > wallMs + futureToleranceMs) return FixTier.UNUSABLE
      if (wallMs - fix.timestampMs > MAX_FIX_AGE_MS) return FixTier.UNUSABLE
      if (fix.provider == GPS_PROVIDER) return FixTier.PRECISE
      val accuracy = fix.accuracyM ?: return FixTier.UNUSABLE
      if (!accuracy.isFinite() || accuracy < 0f) return FixTier.UNUSABLE
      return when {
        accuracy <= MAX_NON_GPS_ACCURACY_M -> FixTier.PRECISE
        accuracy <= MAX_COARSE_ACCURACY_M -> FixTier.COARSE
        else -> FixTier.UNUSABLE
      }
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

  /**
   * `HH:mm:ss` in UTC for `TAG_GPS_TIMESTAMP` (T15 P1).
   *
   * androidx.exifinterface 1.3.7 `setAttribute` only accepts this shape
   * for GPSTimeStamp (its `GPS_TIMESTAMP_PATTERN` is
   * `^(\d{2}):(\d{2}):(\d{2})$`, verified from the AAR bytecode) and
   * normalizes it to the rational EXIF form itself (`H/1,M/1,S/1` via
   * `Integer.parseInt` on each group, same as `setGpsInfo` feeds it).
   * Emitting the rational form directly was rejected with
   * `Invalid value for GPSTimeStamp` on every GPS write (logcat-1128
   * line 105579), losing the GPS time; zero-padded `HH:mm:ss` is
   * accepted and stored as the rational value.
   */
  fun formatGpsTimestamp(timeMs: Long): String {
    val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US)
    cal.timeInMillis = timeMs
    return String.format(
      Locale.US, "%02d:%02d:%02d",
      cal.get(Calendar.HOUR_OF_DAY),
      cal.get(Calendar.MINUTE),
      cal.get(Calendar.SECOND)
    )
  }
}
