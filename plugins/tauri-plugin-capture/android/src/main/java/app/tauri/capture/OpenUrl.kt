package app.tauri.capture

/**
 * T33 S7: https-only guard for the `openUrl` command (JVM-testable).
 *
 * Google Play requires the privacy-policy link inside the app. Only
 * `https:` URLs may leave the app: the command rejects anything else
 * before touching the browser. The TS side mirrors this in
 * `apps/mobile/src/lib/privacy.ts` (`isHttpsUrl`) so `window.open`
 * never sees a non-https URL either. Error literals are mirrored in
 * `apps/mobile/src/lib/errors.ts` (es+en) and pinned by the
 * `OPEN_URL_ERR_*` fixture in `errors.test.ts` — rename on both sides.
 */
object OpenUrl {

  const val OPEN_URL_ERR_INVALID = "Enlace no válido"
  const val OPEN_URL_ERR_FAILED = "No se pudo abrir el enlace"

  /**
   * True only for non-blank `https://` URLs. Case-sensitive on purpose:
   * every URL the app opens is a lowercase constant, and anything
   * exotic (`HTTPS://`, whitespace-padded, null) stays inside.
   */
  @JvmStatic
  fun isAllowedUrl(url: String?): Boolean {
    if (url.isNullOrEmpty()) return false
    return url.startsWith("https://")
  }
}
