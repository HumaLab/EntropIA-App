package com.entropia.app

import android.content.res.Configuration
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat

/**
 * I7 S12/S13: the system bars follow the WebView theme.
 *
 * Why this way: the web layer already writes the scheme into
 * `<meta name="theme-color">` (`themeMetaColor`), but Android never
 * honors that meta — hence L10 (dark theme with dark status icons on
 * dark). A JS interface or a native preference copy would add a
 * channel the app must keep in sync; instead `onResume` (and
 * `onConfigurationChanged`) reads the same source the CSS uses —
 * `document.documentElement.dataset.theme`, written by `applyTheme` —
 * through one `evaluateJavascript`, and falls back to the system
 * night mode. The fallback also covers the pre-paint resume and
 * matches the default «system» preference, so the bars are right
 * even before the first paint or when the WebView is not ready yet.
 */
class MainActivity : TauriActivity() {
  private var appWebView: WebView? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    applySystemBarIcons(systemDark())
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    appWebView = webView
    applySystemBarIcons(systemDark())
  }

  override fun onResume() {
    super.onResume()
    refreshBarsFromWebTheme()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    refreshBarsFromWebTheme()
  }

  /** Web theme when known (`dark`/`light`), else the system night mode. */
  private fun refreshBarsFromWebTheme() {
    val view = appWebView
    if (view == null) {
      applySystemBarIcons(systemDark())
      return
    }
    try {
      view.evaluateJavascript(
        "(function(){try{return document.documentElement.dataset.theme||''}catch(e){return ''}})()"
      ) { value ->
        applySystemBarIcons(isDarkTheme(value?.trim('"')))
      }
    } catch (_: Exception) {
      applySystemBarIcons(systemDark())
    }
  }

  private fun isDarkTheme(webTheme: String?): Boolean {
    if (webTheme == "light") return false
    if (webTheme == "dark") return true
    return systemDark()
  }

  private fun systemDark(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
      Configuration.UI_MODE_NIGHT_YES

  /** Light icons on dark bars, dark icons on light bars. */
  private fun applySystemBarIcons(dark: Boolean) {
    try {
      val controller = WindowCompat.getInsetsController(window, window.decorView)
      controller.isAppearanceLightStatusBars = !dark
      controller.isAppearanceLightNavigationBars = !dark
    } catch (_: Exception) {
    }
  }
}
