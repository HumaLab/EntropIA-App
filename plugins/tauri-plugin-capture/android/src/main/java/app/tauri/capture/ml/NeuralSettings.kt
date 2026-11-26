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
}
