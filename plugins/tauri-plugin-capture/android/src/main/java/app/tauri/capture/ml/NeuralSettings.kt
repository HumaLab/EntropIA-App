package app.tauri.capture.ml

/**
 * T6 S7 phase-1c mode gate (pure JVM, no Android imports): decides
 * whether the neural orientation may run for one auto-correct job.
 *
 * - "classic" (default) behaves exactly like today: no model, the
 *   classic pipeline decides.
 * - "smart" ("Inteligente") uses installed INTELLIGENT-tier models.
 * - "advanced" ("Avanzada") also uses ADVANCED-tier models (none
 *   exist yet, so today it behaves like "smart").
 *
 * The per-feature toggle (`ml.docOrientation`, default true) is only
 * meaningful when the mode is not classic. Downloads are always
 * explicit (the Models screen), so reaching this gate with no
 * installed file simply means classic, never a download.
 */
object NeuralSettings {

  const val MODE_CLASSIC = "classic"
  const val MODE_SMART = "smart"
  const val MODE_ADVANCED = "advanced"

  /** Catalog id of the page-orientation model (INTELLIGENT tier). */
  const val ORIENTATION_MODEL_ID = "pp-lcnet-doc-ori"

  /** Catalog id of the page-corner model (INTELLIGENT tier, S4/S6). */
  const val CORNER_MODEL_ID = "docquadnet-256"

  /** T12 S5/S7 catalog id of the page-dewarp model (ADVANCED tier). */
  const val DEWARP_MODEL_ID = "uvdoc"

  /** T39 S4 catalog id of the text-recognition model (every mode, D1). */
  const val OCR_MODEL_ID = "ocr"

  /**
   * T50 S4 catalog id of the fast text-recognition model (candidate B
   * of T38: same tiny detector, tiny recognizer with its own dict).
   * Same gate as [OCR_MODEL_ID] (D1: every mode, installed + runtime).
   */
  const val OCR_FAST_MODEL_ID = "ocr-fast"

  /**
   * T39/T40 S4/S7 gate for text recognition: the ORT runtime packaged
   * and the ocr model installed and verified. No mode gate (D1): OCR
   * runs on demand from any mode once its model is downloaded, and
   * without it the command rejects naming the missing model.
   *
   * T50 S4: the gate is per model id — the caller passes the resolved
   * id (`ocr` or `ocr-fast`) and its own installed flag.
   */
  fun shouldUseOcr(runtimeAvailable: Boolean, modelInstalled: Boolean): Boolean =
    runtimeAvailable && modelInstalled

  /**
   * T50 S4/S6: resolves the `recognize_text` model arg: missing/blank
   * means the full model (`ocr`); the two catalog ids pass through;
   * anything else is null (the caller rejects with OCR_ERR_FAILED,
   * never a guess). Pure and JVM-tested.
   */
  fun resolveOcrModelId(raw: String?): String? {
    val id = raw?.trim().orEmpty()
    if (id.isEmpty()) return OCR_MODEL_ID
    if (id == OCR_MODEL_ID || id == OCR_FAST_MODEL_ID) return id
    return null
  }

  /**
   * D6 step 3: the «Recorte automático» slider level (1..5, default 3).
   * Lenient: anything unparseable or out of range clamps into 1..5 with
   * 3 (the recommended middle) as the fallback, so a corrupt setting
   * can never crash the policy or silently disable the crop.
   */
  const val CROP_LEVEL_DEFAULT = 3

  fun parseCropLevel(raw: String?): Int {
    val parsed = raw?.trim()?.toIntOrNull() ?: return CROP_LEVEL_DEFAULT
    return parsed.coerceIn(1, 5)
  }

  /**
   * Lenient mode parse: anything but a clean "smart"/"advanced" is
   * classic (unknown values must never enable the neural path).
   */
  fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
    MODE_SMART -> MODE_SMART
    MODE_ADVANCED -> MODE_ADVANCED
    else -> MODE_CLASSIC
  }

  /**
   * True only when every gate holds for the page-corner model: a
   * neural mode, the `ml.pageCorners` toggle on, the ORT runtime
   * packaged, and the docquadnet-256 file installed and verified.
   * Same gate shape as [shouldUseNeural] (S4 tiering, S6 preservation
   * via the P4 hull-agreement policy in `AutoCorrect`).
   */
  fun shouldUseCorners(
    modeRaw: String?,
    featureOn: Boolean,
    runtimeAvailable: Boolean,
    modelInstalled: Boolean
  ): Boolean = shouldUseNeural(modeRaw, featureOn, runtimeAvailable, modelInstalled)

  /**
   * True only when every gate holds: a neural mode, the per-feature
   * toggle on, the ORT runtime packaged, and the model file installed
   * and verified on disk.
   */
  fun shouldUseNeural(
    modeRaw: String?,
    featureOn: Boolean,
    runtimeAvailable: Boolean,
    modelInstalled: Boolean
  ): Boolean {
    if (!featureOn) return false
    if (normalizeMode(modeRaw) == MODE_CLASSIC) return false
    if (!runtimeAvailable) return false
    return modelInstalled
  }

  /**
   * T12 S5/S7 gate for the page-dewarp model: Advanced mode, the ORT
   * runtime packaged, and the uvdoc file installed and verified. No
   * per-feature toggle (the PageEditor toggle + the curvature
   * suggestion own the UX); Smart/Classic never dewarp. Missing model
   * or runtime behaves exactly like today (geometric edit only).
   */
  fun shouldUseDewarp(
    modeRaw: String?,
    runtimeAvailable: Boolean,
    modelInstalled: Boolean
  ): Boolean {
    if (normalizeMode(modeRaw) != MODE_ADVANCED) return false
    if (!runtimeAvailable) return false
    return modelInstalled
  }

  /**
   * T30-B S5/S7 gate for the AUTOMATIC flatten (the frozen A7 variant
   * in the background auto-correct worker, after the quad +
   * orientation + deskew steps; never in Simple/Classic/Smart mode).
   * Beyond [shouldUseDewarp] it needs the Settings switch
   * (`ml.flattenAuto`, default ON) and the GRID weights installed
   * ([gridModelInstalled]: the active spec is the grid revision — with
   * only the legacy weights the manual «Aplanar página» keeps working
   * and the automatic flatten is skipped). The worker additionally
   * requires an applied page quad (no page found means nothing to
   * flatten); failures fall back to the non-flattened result silently.
   */
  fun shouldAutoFlatten(
    modeRaw: String?,
    featureOn: Boolean,
    runtimeAvailable: Boolean,
    gridModelInstalled: Boolean
  ): Boolean {
    if (!featureOn) return false
    if (normalizeMode(modeRaw) != MODE_ADVANCED) return false
    if (!runtimeAvailable) return false
    return gridModelInstalled
  }
}
