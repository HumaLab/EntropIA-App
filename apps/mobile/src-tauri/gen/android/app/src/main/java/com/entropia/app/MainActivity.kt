package com.entropia.app

import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/**
 * I7 S12/S13: the system bars follow the WebView theme.
 *
 * Why this way: the web layer (`theme.ts applyTheme`) writes the scheme
 * into `document.documentElement.dataset.theme` (the CSS source) and
 * notifies every change directly through the `EntropiaTheme`
 * JavascriptInterface below — no plugin command, no polling. Cold-start
 * and rotation reads go through `refreshBarsFromWebTheme` (bounded
 * retry with a system fallback), so the icons contrast with the bar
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
  /** Owns every delayed bar/inset re-read; cleared in onDestroy. */
  private var mainHandler: Handler? = null
  /** Guards the bounded inset-priming chain against overlaps. */
  private var primeGeneration = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    mainHandler = Handler(Looper.getMainLooper())
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    applySystemBarIcons(systemDark())
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    appWebView = webView
    // T37: the web layer (`theme.ts applyTheme`) notifies every scheme
    // change directly — no plugin command, no polling.
    try {
      webView.addJavascriptInterface(ThemeBridge(), "EntropiaTheme")
    } catch (_: Exception) {
    }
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
    // The web matchMedia listener re-applies `dataset.theme`
    // asynchronously after rotation: read now (old value) and again
    // once the web side has settled.
    refreshBarsFromWebTheme()
    mainHandler?.postDelayed({ refreshBarsFromWebTheme() }, 350)
  }

  override fun onDestroy() {
    // T37: no priming/theme retry may outlive the activity.
    primeGeneration++
    try {
      mainHandler?.removeCallbacksAndMessages(null)
    } catch (_: Exception) {
    }
    appWebView = null
    super.onDestroy()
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
    // T37: repeated onResume calls start overlapping chains without
    // this — only the newest generation may schedule or inject.
    primeGeneration++
    val generation = primeGeneration
    var attempts = 0
    var steady = 0
    fun attempt() {
      if (generation != primeGeneration) return
      val view = appWebView ?: return
      if (attempts >= 40) return
      attempts++
      try {
        view.evaluateJavascript(
          "(function(){try{return document.documentElement.style.getPropertyValue('--sys-top')||''}catch(e){return ''}})()"
        ) { value ->
          if (generation != primeGeneration) return@evaluateJavascript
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
          if (steady < 12) mainHandler?.postDelayed({ attempt() }, 250)
        }
      } catch (_: Exception) {
      }
    }
    mainHandler?.postDelayed({ attempt() }, 250)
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
  private fun refreshBarsFromWebTheme(attempt: Int = 0) {
    val view = appWebView
    if (view == null) {
      applySystemBarIcons(systemDark())
      return
    }
    try {
      view.evaluateJavascript(
        "(function(){try{return document.documentElement.dataset.theme||''}catch(e){return ''}})()"
      ) { value ->
        val theme = value?.trim('"')
        if (theme.isNullOrEmpty()) {
          // Cold start: the live document is not there yet. Retry
          // bounded; the system fallback keeps the bars readable meanwhile.
          applySystemBarIcons(systemDark())
          if (attempt < 12) {
            mainHandler?.postDelayed({ refreshBarsFromWebTheme(attempt + 1) }, 250)
          }
          return@evaluateJavascript
        }
        applySystemBarIcons(isDarkTheme(theme))
      }
    } catch (_: Exception) {
      applySystemBarIcons(systemDark())
    }
  }

  /** `theme.ts applyTheme` notifies every scheme change directly. */
  private inner class ThemeBridge {
    @JavascriptInterface
    fun onTheme(theme: String) {
      runOnUiThread { applySystemBarIcons(isDarkTheme(theme.trim().trim('"'))) }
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
