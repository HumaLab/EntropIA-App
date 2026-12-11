package com.entropia.app

import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/**
 * F1 (system bars): in gesture navigation the system handle draws over
 * fixed bottom bars in the WebView (`env(safe-area-inset-bottom)` is
 * 0). The system-bar insets are forwarded as `--sys-top` /
 * `--sys-bottom` (CSS px) on the root element on every inset change;
 * app.css pads fixed bottom bars with the bottom one. The top bar is
 * untouched (it already clears the status bar on the S22 captures).
 */
class MainActivity : TauriActivity() {
  private var appWebView: WebView? = null
  /** Owns every delayed inset re-read; cleared in onDestroy. */
  private var mainHandler: Handler? = null
  /** Guards the bounded inset-priming chain against overlaps. */
  private var primeGeneration = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    mainHandler = Handler(Looper.getMainLooper())
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
  }

  override fun onWebViewCreate(webView: WebView) {
    super.onWebViewCreate(webView)
    appWebView = webView
    forwardSystemInsets(webView)
    // Also prime here: the first `onResume` can precede the WebView
    // (Rust creates it during `onCreate`), which would no-op the
    // resume prime and leave a cold start unprimed. The bounded
    // read-back retry sticks as soon as the live document exists.
    primeSystemInsets()
  }

  override fun onResume() {
    super.onResume()
    primeSystemInsets()
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    primeSystemInsets()
  }

  override fun onDestroy() {
    // No priming retry may outlive the activity.
    primeGeneration++
    try {
      mainHandler?.removeCallbacksAndMessages(null)
    } catch (_: Exception) {
    }
    appWebView = null
    super.onDestroy()
  }

  /**
   * The first dispatch can land before the app document exists — an
   * early inject hits a transient page that the app load then
   * replaces, so a cold-started app keeps `--sys-bottom` empty until
   * the next inset change. The listener owns every change; this primes
   * the live document: dispatch and inject now, then keep verifying
   * the read-back until it holds steady — a replacement mid-prime
   * resets the streak. Bounded (40 × 250 ms; warm resumes settle
   * after a few evals).
   */
  private fun primeSystemInsets() {
    val webView = appWebView ?: return
    try {
      ViewCompat.requestApplyInsets(webView)
    } catch (_: Exception) {
    }
    applyCurrentInsets()
    // Repeated onResume calls start overlapping chains without this —
    // only the newest generation may schedule or inject.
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
          "(function(){try{return document.documentElement.style.getPropertyValue('--sys-bottom')||''}catch(e){return ''}})()"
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
   * The `onWebViewCreate` request can land before the WebView
   * attaches, losing the first dispatch until the next inset change
   * (rotation, keyboard). The listener stays for in-flight changes;
   * this synchronous read closes the cold-start gap. Best-effort:
   * without a view or insets the last injected values stand.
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
   * Forwards the effective system-bar overlap as `--sys-top` /
   * `--sys-bottom` (CSS px) on the root element on every inset
   * change (see [injectSystemInsets] for the overlap math). Strictly
   * read-only: no padding/margin is touched and the insets are never
   * consumed — the return value runs the view's default handling
   * (`ViewCompat.onApplyWindowInsets`), so the dispatch to the
   * WebView's children is exactly the platform one. Best-effort
   * inject: a dead WebView keeps its last values.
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
      // F1 (effective insets): inject only the overlap between the
      // WebView and the system bars. In edge-to-edge (this API 35
      // emulator) the WebView fills the screen, so the full bar
      // insets apply; where the WebView already starts below the
      // status bar (S22 0.1.38 captures) the offset cancels them and
      // no double padding is added. `getLocationOnScreen` is the
      // WebView's top in screen px; the bottom overlap is the part of
      // the view hidden behind the navigation bar.
      val density = webView.resources.displayMetrics.density
      val loc = IntArray(2)
      webView.getLocationOnScreen(loc)
      val viewH = webView.height
      val screenH = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
        try {
          windowManager.currentWindowMetrics.bounds.height()
        } catch (_: Exception) {
          0
        }
      } else {
        webView.resources.displayMetrics.heightPixels
      }
      val (effTopPx, effBottomPx) = if (viewH <= 0 || screenH <= 0) {
        // Not laid out yet: fall back to the raw bar insets; the
        // insets listener corrects them once layout lands.
        topPx to bottomPx
      } else {
        maxOf(0, topPx - loc[1]) to maxOf(0, loc[1] + viewH - screenH + bottomPx)
      }
      val top = (effTopPx / density).roundToInt()
      val bottom = (effBottomPx / density).roundToInt()
      webView.evaluateJavascript(
        "(function(){try{var r=document.documentElement.style;" +
          "r.setProperty('--sys-top','" + top + "px');" +
          "r.setProperty('--sys-bottom','" + bottom + "px');}catch(e){}})()"
      ) { _ -> }
    } catch (_: Exception) {
    }
  }
}
