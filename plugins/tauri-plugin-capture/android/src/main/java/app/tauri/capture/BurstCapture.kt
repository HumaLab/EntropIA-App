package app.tauri.capture

import java.util.Locale

/**
 * R11 S11 photo burst (pure, JVM-tested): the camera stays open and
 * each shutter press saves one photo; «Listo» returns every shot.
 *
 * The document session already works this way
 * (`capture_document_session`); the photo burst reuses that mode with
 * the `photo-` file prefix. This object holds every branch-free
 * decision that does not need Android views so the JVM tests pin it:
 * accessibility labels in es/en (app language when passed, else the
 * device locale), zero-padded session file names, the «Listo» enable
 * rule, and the alignment of per-shot reports with the files that
 * survived (filtered-out shots drop their own entries by index).
 */
object BurstCapture {
  /** Session file prefix for photo bursts (`photo-…`) vs documents (`doc-…`). */
  const val PHOTO_PREFIX = "photo"

  /** Intent extra carrying per-shot horizontal accuracies (S6, meters):
   * a `DoubleArray` parallel to the raw paths (`NaN` = no fix). The
   * camera activity sends it; older activities omit it and every shot
   * reads null (status-only, never a fabricated number). */
  const val ACCURACIES_EXTRA = "accuracies"

  /** Intent extra carrying the single-shot horizontal accuracy (S6,
   * meters, `NaN` = no fix). Older activities omit it. */
  const val ACCURACY_EXTRA = "accuracy"

  /** Session file prefix for document pages (`doc-…`). */
  const val DOCUMENT_PREFIX = "doc"

  /** True for Spanish labels: explicit app language wins, else the device locale. */
  fun isSpanish(lang: String?): Boolean {
    if (lang == "es") return true
    if (lang == "en") return false
    return try {
      Locale.getDefault().language == "es"
    } catch (_: Exception) {
      true
    }
  }

  /** Round-shutter accessibility label (no text-heavy rectangles). */
  fun shutterDescription(lang: String?): String =
    if (isSpanish(lang)) "Sacar foto" else "Take photo"

  /** «Listo» check-button label, carrying the shot count. */
  fun doneDescription(lang: String?, count: Int): String =
    if (isSpanish(lang)) "Listo ($count)" else "Done ($count)"

  /** Close (X) accessibility label. */
  fun closeDescription(lang: String?): String =
    if (isSpanish(lang)) "Cerrar" else "Close"

  /**
   * R14 S7 in-camera delete: accessibility label of the «delete last
   * shot» control next to the session thumbnail (`es`/`en`).
   */
  fun deleteDescription(lang: String?): String =
    if (isSpanish(lang)) "Eliminar última" else "Delete last"

  /**
   * I7 S12/S13 top bar: mode pill per session kind (`FOTO` for the
   * photo burst, `DOCUMENTO` for document pages).
   */
  fun modeLabel(lang: String?, photo: Boolean): String =
    if (isSpanish(lang)) {
      if (photo) "FOTO" else "DOCUMENTO"
    } else {
      if (photo) "PHOTO" else "DOCUMENT"
    }

  /**
   * I7 S12 top bar: destination under the mode («va a {lote}»). Null
   * when the batch name never reached the activity, so the bar shows
   * only the mode pill (the plugin passes no batch name today).
   */
  fun destinationLabel(lang: String?, batchName: String?): String? {
    val batch = normalizeBatchName(batchName) ?: return null
    return if (isSpanish(lang)) "va a $batch" else "to $batch"
  }

  /**
   * I8 (c): batch name for the camera intent extra. Trimmed, null
   * when blank — a blank destination means "no destination" and the
   * top bar shows only the mode pill.
   */
  fun normalizeBatchName(batchName: String?): String? {
    val batch = batchName?.trim().orEmpty()
    return batch.ifEmpty { null }
  }

  /**
   * I8 (a): GPS confirm dialog in the app language (`lang` `es`/`en`,
   * else the device locale via [isSpanish]). Buttons read «Ahora no» /
   * «Permitir» (natural rioplatense-neutral Spanish), never «Sí»/«No».
   */
  fun gpsConfirmMessage(lang: String?): String =
    if (isSpanish(lang)) "¿Guardar la ubicación precisa en las fotos y documentos?"
    else "Save the precise location in photos and documents?"

  /** I8 (a): GPS dialog allow action in the app language. */
  fun gpsConfirmAllow(lang: String?): String =
    if (isSpanish(lang)) "Permitir" else "Allow"

  /** I8 (a): GPS dialog dismiss action in the app language. */
  fun gpsConfirmLater(lang: String?): String =
    if (isSpanish(lang)) "Ahora no" else "Not now"

  /**
   * I7 S10/S12 armed pill: the question with its visible countdown
   * («¿Eliminar la última toma? (5 s)», ticking down to 1 s).
   */
  fun armedDeleteLabel(lang: String?, secondsLeft: Int): String =
    if (isSpanish(lang)) "¿Eliminar la última toma? ($secondsLeft s)"
    else "Delete the last shot? ($secondsLeft s)"

  /**
   * I7 S10/S12 armed pill action (explicit words, no emoji/glyph).
   */
  fun confirmDeleteLabel(lang: String?): String =
    if (isSpanish(lang)) "Sí, eliminar" else "Yes, delete"

  /** «Listo» is enabled only with at least one shot and no capture in flight. */
  fun doneEnabled(count: Int, busy: Boolean): Boolean = !busy && count > 0

  /**
   * R14 S7 in-camera delete rule: shown/enabled only with at least
   * one confirmed shot and no capture in flight. While a shot is
   * still being written (`busy`) the delete stays disabled, so it can
   * never race the save — the last entry always exists on disk when
   * the button answers.
   */
  fun deleteEnabled(count: Int, busy: Boolean): Boolean = !busy && count > 0

  /**
   * R14 S7 in-camera delete: drops the LAST shot from every parallel
   * session list in lockstep and returns its path (for the best-effort
   * `File.delete()`); earlier shots are untouched. At zero shots it is
   * a no-op returning null. Never touches the store: rows, auto-
   * correct and auto-OCR only start at «Listo» in JS. Callers must
   * keep the button disabled while `busy` (see [deleteEnabled]) so a
   * shot still being written cannot be removed mid-save.
   */
  fun removeLastShot(
    paths: MutableList<String>,
    locations: MutableList<String>,
    latitudes: MutableList<Double>,
    longitudes: MutableList<Double>,
    takenAt: MutableList<Long>,
    accuracies: MutableList<Double>
  ): String? {
    if (paths.isEmpty()) return null
    val removed = paths.removeAt(paths.lastIndex)
    val target = paths.size
    // Parallel lists always grow together with `paths`; trim each one
    // back to the same size so they stay aligned (a shorter list is
    // left alone — nothing may fabricate or shift an entry).
    while (locations.size > target) locations.removeAt(target)
    while (latitudes.size > target) latitudes.removeAt(target)
    while (longitudes.size > target) longitudes.removeAt(target)
    while (takenAt.size > target) takenAt.removeAt(target)
    while (accuracies.size > target) accuracies.removeAt(target)
    return removed
  }

  /** Zero-padded session file name (`photo-20240101-120000-003.jpg`). */
  fun sessionFileName(prefix: String, stamp: String, index: Int): String {
    val safe = if (prefix == PHOTO_PREFIX) PHOTO_PREFIX else DOCUMENT_PREFIX
    return "$safe-$stamp-${index.toString().padStart(3, '0')}.jpg"
  }

  /** Normalizes the file prefix extra: only `photo` opts out of `doc`. */
  fun normalizePrefix(prefix: String?): String =
    if (prefix == PHOTO_PREFIX) PHOTO_PREFIX else DOCUMENT_PREFIX

  /**
   * Per-shot reports aligned with the files that survived.
   *
   * The activity records one location + fix per captured page in order;
   * filtered-out files (zero bytes, unreadable) drop their entries by
   * index so every returned list parallels `paths`. A `NaN` fix or a
   * missing array becomes `null` (no fix). An `approximate` report
   * survives as-is (the milder banner); any other unknown or missing
   * report becomes `"none"` (never a precise claim).
   */
  /**
   * S6 provenance: per-shot capture times parallel to `paths`.
   * Entries of filtered-out shots drop by index, like [alignResults];
   * a missing array (older natives) yields nulls — the caller falls
   * back to the session-return time instead of fabricating one.
   */
  fun alignTakenAt(
    rawTakenAt: LongArray?,
    kept: List<Boolean>
  ): List<Long?> {
    if (rawTakenAt == null || rawTakenAt.size < kept.size) {
      return kept.map { null }
    }
    val out = mutableListOf<Long?>()
    for (i in kept.indices) {
      if (!kept[i]) continue
      out.add(rawTakenAt[i])
    }
    return out
  }

  /**
   * Per-shot horizontal accuracies (meters) aligned with the files
   * that survived. A `NaN` (or any non-finite or negative) entry, or a
   * missing/short array (older activities omit the extra), becomes
   * `null` — no accuracy is ever fabricated. Filtered-out shots drop
   * their entries by index, like [alignResults].
   */
  fun alignAccuracies(
    rawAccuracies: DoubleArray?,
    kept: List<Boolean>
  ): List<Double?> {
    if (rawAccuracies == null || rawAccuracies.size < kept.size) {
      return kept.map { null }
    }
    val out = mutableListOf<Double?>()
    for (i in kept.indices) {
      if (!kept[i]) continue
      val accuracy = rawAccuracies[i]
      out.add(if (accuracy.isFinite() && accuracy >= 0.0) accuracy else null)
    }
    return out
  }

  data class Aligned(
    val paths: List<String>,
    val locations: List<String>,
    val latitudes: List<Double?>,
    val longitudes: List<Double?>
  )

  fun alignResults(
    rawPaths: List<String>,
    reportedLocations: List<String>,
    latitudes: DoubleArray?,
    longitudes: DoubleArray?,
    kept: List<Boolean>
  ): Aligned {
    val paths = mutableListOf<String>()
    val locations = mutableListOf<String>()
    val lats = mutableListOf<Double?>()
    val lons = mutableListOf<Double?>()
    for (i in rawPaths.indices) {
      if (i >= kept.size || !kept[i]) continue
      paths.add(rawPaths[i])
      val reported = reportedLocations.getOrNull(i)
      locations.add(when (reported) {
        GpsLocation.LOCATION_WRITTEN -> GpsLocation.LOCATION_WRITTEN
        GpsLocation.LOCATION_APPROXIMATE -> GpsLocation.LOCATION_APPROXIMATE
        else -> GpsLocation.LOCATION_NONE
      })
      val lat = latitudes?.getOrNull(i)
      val lon = longitudes?.getOrNull(i)
      lats.add(if (lat != null && GpsLocation.isFixCoord(lat)) lat else null)
      lons.add(if (lon != null && GpsLocation.isFixCoord(lon)) lon else null)
    }
    return Aligned(paths, locations, lats, lons)
  }
}
