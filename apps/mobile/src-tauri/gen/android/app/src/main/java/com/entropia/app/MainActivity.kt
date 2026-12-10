package com.entropia.app

import android.content.res.Configuration
import android.os.Bundle
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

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
 *
 * I8 (e): in gesture navigation the system handle draws over fixed
 * bottom bars in the WebView (`env(safe-area-inset-bottom)` is 0).
 * The system-bar insets are forwarded as `--sys-top` / `--sys-bottom`
 * (CSS px) on the root element on every inset change; app.css pads
 * fixed bars with them.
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
    forwardSystemInsets(webView)
    // Also prime here: the first `onResume` can precede the WebView
    // (Rust creates it during `onCreate`), which would no-op the
    // resume prime and leave a cold start unprimed. The bounded
    // read-back retry sticks as soon as the live document exists.
    primeSystemInsets()
  }

  override fun onResume() {
    super.onResume()
    refreshBarsFromWebTheme()
    primeSystemInsets()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    refreshBarsFromWebTheme()
  }

  /**
   * I8 (e): the first dispatch can land before the app document
   * exists — an early inject hits a transient page that the app load
   * then replaces, so a cold-started app kept `--sys-top` empty (and
   * the top strip dead) until the next inset change. The listener
   * owns every change; this primes the live document: dispatch and
   * inject now, then keep verifying the read-back until it holds
   * steady — a replacement mid-prime resets the streak. Bounded
   * (40 × 250 ms; warm resumes settle after a few evals).
   */
  private fun primeSystemInsets() {
    val webView = appWebView ?: return
    try {
      ViewCompat.requestApplyInsets(webView)
    } catch (_: Exception) {
    }
    applyCurrentInsets()
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    var attempts = 0
    var steady = 0
    fun attempt() {
      val view = appWebView ?: return
      if (attempts >= 40) return
      attempts++
      try {
        view.evaluateJavascript(
          "(function(){try{return document.documentElement.style.getPropertyValue('--sys-top')||''}catch(e){return ''}})()"
        ) { value ->
          if (value?.trim('"').isNullOrEmpty()) {
            steady = 0
            try {
              ViewCompat.requestApplyInsets(view)
            } catch (_: Exception) {
            }
            applyCurrentInsets()
          } else {
            steady++
          }
          if (steady < 12) handler.postDelayed({ attempt() }, 250)
        }
      } catch (_: Exception) {
      }
    }
    handler.postDelayed({ attempt() }, 250)
  }

  /**
   * I8 (e): the `onWebViewCreate` request can land before the WebView
   * attaches, losing the first dispatch until the next inset change
   * (rotation, keyboard) — a cold-started app keeps `--sys-top` empty
   * and draws tappable chrome under the StatusBar window, where the
   * system swallows every touch. The listener stays for in-flight
   * changes; this synchronous read closes the cold-start gap.
   * Best-effort: without a view or insets the last injected values
   * stand.
   */
  private fun applyCurrentInsets() {
    val webView = appWebView ?: return
    val (topPx, bottomPx) = readBarInsets() ?: return
    injectSystemInsets(webView, topPx, bottomPx)
  }

  /**
   * Synchronous bar insets without needing a prior dispatch (the
   * cold-start gap above). API 30+ reads the window metrics
   * directly; older releases fall back to the last dispatched root
   * insets, if any. Null when nothing is known yet.
   */
  private fun readBarInsets(): Pair<Int, Int>? {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
      try {
        val types = android.view.WindowInsets.Type.systemBars() or
          android.view.WindowInsets.Type.displayCutout()
        val insets = windowManager.currentWindowMetrics.windowInsets
          .getInsetsIgnoringVisibility(types)
        return insets.top to insets.bottom
      } catch (e: Exception) {
        null
      }
    }
    return try {
      val view = appWebView ?: return null
      val root = ViewCompat.getRootWindowInsets(view) ?: return null
      val bars = root.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      bars.top to bars.bottom
    } catch (_: Exception) {
      null
    }
  }

  /**
   * I8 (e): forwards the system-bar insets as `--sys-top` /
   * `--sys-bottom` (CSS px) on the root element on every inset change.
   * Strictly read-only: no padding/margin is touched and the insets
   * are never consumed — the return value runs the view's default
   * handling (`ViewCompat.onApplyWindowInsets`), so the dispatch to
   * the WebView's children is exactly the platform one. A custom
   * listener that returns the insets itself replaces that dispatch
   * and starves internal children of their insets (top-strip taps
   * die). Best-effort inject: a dead WebView keeps its last values.
   */
  private fun forwardSystemInsets(webView: WebView) {
    ViewCompat.setOnApplyWindowInsetsListener(webView) { v, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      injectSystemInsets(webView, bars.top, bars.bottom)
      ViewCompat.onApplyWindowInsets(v, insets)
    }
    try {
      ViewCompat.requestApplyInsets(webView)
    } catch (_: Exception) {
    }
  }

  private fun injectSystemInsets(webView: WebView, topPx: Int, bottomPx: Int) {
    try {
      val density = webView.resources.displayMetrics.density
      val top = (topPx / density).roundToInt()
      val bottom = (bottomPx / density).roundToInt()
      webView.evaluateJavascript(
        "(function(){try{var r=document.documentElement.style;" +
          "r.setProperty('--sys-top','" + top + "px');" +
          "r.setProperty('--sys-bottom','" + bottom + "px');}catch(e){}})()"
      ) { _ -> }
    } catch (_: Exception) {
    }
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
