package app.tauri.capture

/**
 * T15 P1 rotation defect (S6-S7): a mid-burst rotation recreates
 * `CameraXCaptureActivity` and the memory-only session (directory,
 * prefix, taken shots and their per-shot reports) is lost while the
 * files stay orphaned on disk.
 *
 * The activity persists a snapshot of the session through
 * `onSaveInstanceState` and restores it on recreation, never deleting
 * already-captured shots. This snapshot is the pure, JVM-testable
 * half: it travels as a `Map` of Bundle-compatible values (String,
 * ArrayList<String>, DoubleArray, LongArray, Boolean, nullable
 * String) so the activity only copies entries in and out of the
 * `Bundle` without branching. Any corrupt shape restores as null and
 * the activity falls back to a fresh session in the same directory
 * instead of misaligning per-shot reports.
 */
data class CaptureSessionState(
  /** Absolute session directory path (never blank). */
  val sessionDirPath: String,
  /** `photo` or `doc` (normalized through [BurstCapture]). */
  val filePrefix: String,
  /** Taken shots in capture order, parallel to every list below. */
  val paths: List<String>,
  /** Per-shot `written`/`approximate`/`none` reports. */
  val locations: List<String>,
  /** Per-shot latitudes (`Double.NaN` = no fix). */
  val latitudes: List<Double>,
  /** Per-shot longitudes (`Double.NaN` = no fix). */
  val longitudes: List<Double>,
  /** Per-shot wall-clock capture times (epoch ms). */
  val takenAt: List<Long>,
  /** Per-shot horizontal accuracies in meters (`NaN` = unknown). */
  val accuracies: List<Double>,
  /** Whether GPS collection was on for this session. */
  val gpsEnabled: Boolean,
  /** App language for accessibility labels (`es`/`en`, null = device). */
  val appLang: String?
) {
  /** Serializes to Bundle-compatible values (see class KDoc). */
  fun toMap(): Map<String, Any?> {
    return mapOf(
      KEY_DIR to sessionDirPath,
      KEY_PREFIX to filePrefix,
      KEY_PATHS to ArrayList(paths),
      KEY_LOCATIONS to ArrayList(locations),
      KEY_LATITUDES to latitudes.toDoubleArray(),
      KEY_LONGITUDES to longitudes.toDoubleArray(),
      KEY_TAKEN_AT to takenAt.toLongArray(),
      KEY_ACCURACIES to accuracies.toDoubleArray(),
      KEY_GPS to gpsEnabled,
      KEY_LANG to appLang
    )
  }

  companion object {
    const val KEY_DIR = "capture_session_dir"
    const val KEY_PREFIX = "capture_session_prefix"
    const val KEY_PATHS = "capture_session_paths"
    const val KEY_LOCATIONS = "capture_session_locations"
    const val KEY_LATITUDES = "capture_session_latitudes"
    const val KEY_LONGITUDES = "capture_session_longitudes"
    const val KEY_TAKEN_AT = "capture_session_taken_at"
    const val KEY_ACCURACIES = "capture_session_accuracies"
    const val KEY_GPS = "capture_session_gps"
    const val KEY_LANG = "capture_session_lang"

    /** Keys copied between [toMap] and the activity `Bundle`. */
    val BUNDLE_KEYS: List<String> = listOf(
      KEY_DIR, KEY_PREFIX, KEY_PATHS, KEY_LOCATIONS, KEY_LATITUDES,
      KEY_LONGITUDES, KEY_TAKEN_AT, KEY_ACCURACIES, KEY_GPS, KEY_LANG
    )

    /**
     * Strict inverse of [toMap]: null when any required entry is
     * missing, blank (directory), mistyped or when the parallel
     * per-shot arrays disagree in size. The prefix falls back the same
     * way the activity normalizes it; the language may be absent.
     */
    fun fromMap(map: Map<String, Any?>): CaptureSessionState? {
      val dir = map[KEY_DIR] as? String ?: return null
      if (dir.isBlank()) return null
      val prefix = BurstCapture.normalizePrefix(map[KEY_PREFIX] as? String)
      val paths = (map[KEY_PATHS] as? List<*>)?.map { it as? String ?: return null }
        ?: return null
      val locations = (map[KEY_LOCATIONS] as? List<*>)?.map { it as? String ?: return null }
        ?: return null
      val latitudes = (map[KEY_LATITUDES] as? DoubleArray)?.toList() ?: return null
      val longitudes = (map[KEY_LONGITUDES] as? DoubleArray)?.toList() ?: return null
      val takenAt = (map[KEY_TAKEN_AT] as? LongArray)?.toList() ?: return null
      val accuracies = (map[KEY_ACCURACIES] as? DoubleArray)?.toList() ?: return null
      val size = paths.size
      if (locations.size != size || latitudes.size != size || longitudes.size != size ||
        takenAt.size != size || accuracies.size != size
      ) {
        return null
      }
      val gps = map[KEY_GPS] as? Boolean ?: return null
      val lang = map[KEY_LANG]
      if (lang != null && lang !is String) return null
      return CaptureSessionState(
        sessionDirPath = dir,
        filePrefix = prefix,
        paths = paths,
        locations = locations,
        latitudes = latitudes,
        longitudes = longitudes,
        takenAt = takenAt,
        accuracies = accuracies,
        gpsEnabled = gps,
        appLang = lang as? String
      )
    }
  }
}
