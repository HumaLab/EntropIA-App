package app.tauri.capture

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.tauri.Logger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app CameraX capture (T3, S2c/S2d; R11 S11 burst).
 *
 * Single still (T4): [EXTRA_OUTPUT_PATH] receives one JPEG and the
 * camera closes.
 * Session (T3 documents, R11 photo burst): [EXTRA_SESSION] with
 * [EXTRA_OUTPUT_DIR] captures shots in a row — the camera stays open,
 * every shutter press saves one photo (same post-processing: JPEG,
 * GPS rule, EXIF orientation bake, per-shot location result), a
 * non-blocking thumbnail + count confirms each shot, and «Listo»
 * returns every path in [EXTRA_OUTPUT_PATHS]. Cancelling a session
 * deletes its files. [EXTRA_FILE_PREFIX] selects the file prefix
 * (`photo` for the burst, anything else means `doc`).
 *
 * Back camera, maximum sensor resolution capped at 100 MP (contract v1),
 * JPEG quality 90 (phase-0 pending item), no location metadata ever.
 *
 * What you see is what is saved: both Preview and ImageCapture run at
 * 4:3 (`AspectRatio.RATIO_4_3`) with `PreviewView.ScaleType.FIT_CENTER`,
 * so the 20:9 screen letterboxes instead of center-cropping. The saved
 * file keeps the full-resolution 4:3 sensor frame (never cropped).
 *
 * Controls (R11): a classic round shutter (white ring + filled inner
 * disc, pressed animation, 76 dp), a «Listo» check icon button, a close
 * X, and the last-shot thumbnail with a count badge. Dark style, accent
 * #9aa4c7 used sparingly (the enabled «Listo» disc), no text-heavy
 * rectangular buttons. Accessibility labels follow the app language
 * ([EXTRA_LANG] `es`/`en`) or the device locale when absent.
 *
 * The button bar floats above the system navigation bar and display
 * cutout through a window-insets listener, on gesture and 3-button
 * navigation alike.
 */
class CameraXCaptureActivity : AppCompatActivity() {
  companion object {
    const val EXTRA_OUTPUT_PATH = "output_path"
    const val EXTRA_OUTPUT_PATHS = "output_paths"
    const val EXTRA_OUTPUT_DIR = "output_dir"
    const val EXTRA_SESSION = "session"
    const val EXTRA_ERROR = "error"
    const val EXTRA_GPS_ENABLED = "gps_enabled"
    const val EXTRA_LOCATION = "location"
    const val EXTRA_LOCATIONS = "locations"
    // R11 S11 burst: `photo` selects the `photo-` file prefix (document
    // sessions keep `doc-`); anything else (or absent) means `doc`.
    const val EXTRA_FILE_PREFIX = "file_prefix"
    // R11 S11 accessibility: app language (`es`/`en`) for the shutter /
    // done / close labels; absent follows the device locale.
    const val EXTRA_LANG = "lang"
    // R6 S6 fix coordinates: single-capture `latitude`/`longitude`
    // doubles (present only when the fix was written), session
    // `latitudes`/`longitudes` double arrays parallel to `paths`
    // (`Double.NaN` = no fix, see `GpsLocation`).
    const val EXTRA_LATITUDE = "latitude"
    const val EXTRA_LONGITUDE = "longitude"
    const val EXTRA_LATITUDES = "latitudes"
    const val EXTRA_LONGITUDES = "longitudes"
    // S6 provenance: per-shot wall-clock capture times (`LongArray`)
    // parallel to `paths`; each shot's own time for per-item
    // `captured_at`. Absent on older natives (caller falls back).
    const val EXTRA_TAKEN_AT = "taken_at"
    /** Log tag for per-shot GPS diagnostics (provider/accuracy/age/decision, never coordinates). */
    const val GPS_LOG_TAG = "EntropiaGps"

    /** JPEG quality for every capture (phase-0 pending item: ~90). */
    const val JPEG_QUALITY = 90

    /** Round shutter diameter (R11: classic shutter, ≥ 72 dp). */
    const val SHUTTER_DP = 76

    /** Done / thumbnail disc diameter. */
    const val DISC_DP = 60

    /** Close (X) disc diameter. */
    const val CLOSE_DP = 48
  }

  private var imageCapture: ImageCapture? = null
  private var sessionDir: File? = null
  private var filePrefix = BurstCapture.DOCUMENT_PREFIX
  private var appLang: String? = null
  private var sessionPaths: ArrayList<String>? = null
  private var sessionLocations: ArrayList<String>? = null
  private var sessionLatitudes: ArrayList<Double>? = null
  private var sessionLongitudes: ArrayList<Double>? = null
  // S6 provenance: one wall-clock capture time per shot, parallel to
  // the lists above; forwarded as EXTRA_TAKEN_AT for per-item
  // captured_at. Never fabricated: older natives omit the extra and
  // the caller falls back to the session-return time.
  private var sessionTakenAt: ArrayList<Long>? = null
  // Accuracy (m) of the fix written into each shot, NaN when unknown or
  // no fix; forwarded so the app can say «aproximada (±N m)».
  private var sessionAccuracies: ArrayList<Double>? = null
  private var gpsEnabled = false
  private var locationManager: LocationManager? = null
  private var locationListener: LocationListener? = null
  // P33 session cache: every delivery/seed is stamped on the
  // monotonic arrival clock; a coarse delivery never evicts a precise
  // cached fix and GPS-stack clock skew never voids one. Each shot reads
  // the precise-first best fix within 60 s (approximate up to 500 m with
  // recorded accuracy); only with no fix at all it yields no location.
  private val fixCache = GpsLocation.GpsSessionCache()
  private var shutterInner: View? = null
  private var shutterTouch: View? = null
  private var doneButton: Button? = null
  private var thumbView: ImageView? = null
  private var thumbBadge: TextView? = null
  private var bottomBar: View? = null
  private var closeButton: Button? = null
  private var busy = false

  /** Base offsets (px) before the system-bar / cutout insets are added. */
  private var buttonBottomMargin = 64
  private var closeTopMargin = 48

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Draw edge-to-edge (enforced on Android 16): the button bar is
    // lifted above the navigation bar by the insets listener below.
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val session = intent.getBooleanExtra(EXTRA_SESSION, false)
    val outputPath = intent.getStringExtra(EXTRA_OUTPUT_PATH)
    val outputDir = intent.getStringExtra(EXTRA_OUTPUT_DIR)
    filePrefix = BurstCapture.normalizePrefix(intent.getStringExtra(EXTRA_FILE_PREFIX))
    appLang = intent.getStringExtra(EXTRA_LANG)?.takeIf { it == "es" || it == "en" }
    gpsEnabled = intent.getBooleanExtra(EXTRA_GPS_ENABLED, false)
    if (gpsEnabled) startLocationUpdates()
    if (session) {
      if (outputDir.isNullOrEmpty()) {
        fail("Falta la carpeta de salida")
        return
      }
      val dir = File(outputDir)
      if (!isDirectoryReady(dir)) {
        fail("No se pudo crear la carpeta de salida")
        return
      }
      sessionDir = dir
      sessionPaths = arrayListOf()
      sessionLocations = arrayListOf()
      sessionLatitudes = arrayListOf()
      sessionLongitudes = arrayListOf()
      sessionTakenAt = arrayListOf()
      sessionAccuracies = arrayListOf()
    } else if (outputPath.isNullOrEmpty()) {
      fail("Falta la ruta de salida")
      return
    }

    val root = FrameLayout(this).apply {
      setBackgroundColor(Color.parseColor("#07080C"))
    }
    val previewView = PreviewView(this).apply {
      // Letterbox the 4:3 stream on tall screens: the preview shows
      // exactly what will be saved, never a center-crop of it.
      scaleType = PreviewView.ScaleType.FIT_CENTER
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }
    root.addView(previewView)

    closeButton = makeCloseButton().apply {
      setOnClickListener { cancelCapture() }
    }
    root.addView(closeButton)

    if (session) {
      // R11 feedback: a FrameLayout, not a horizontal LinearLayout, so the
      // shutter sits at the exact horizontal center whatever the side
      // controls measure (thumbnail on the left, «Listo» on the right).
      val bar = FrameLayout(this).apply {
        val params = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.MATCH_PARENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.bottomMargin = buttonBottomMargin
        layoutParams = params
      }
      // Left: last-shot thumbnail with count badge (invisible until
      // the first shot confirms without blocking).
      val thumbWrap = FrameLayout(this).apply {
        layoutParams = FrameLayout.LayoutParams(dp(DISC_DP), dp(DISC_DP) + dp(18)).apply {
          gravity = Gravity.START or Gravity.CENTER_VERTICAL
          marginStart = dp(28)
        }
      }
      thumbView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = View.INVISIBLE
        clipToOutline = true
        background = roundedDrawable(Color.parseColor("#1E2230"), 12)
        layoutParams = FrameLayout.LayoutParams(dp(DISC_DP), dp(DISC_DP)).apply {
          gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }
      }
      thumbWrap.addView(thumbView)
      thumbBadge = TextView(this).apply {
        visibility = View.GONE
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        background = circleDrawable(Color.parseColor("#9907080C"))
        layoutParams = FrameLayout.LayoutParams(dp(26), dp(26)).apply {
          gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
      }
      thumbWrap.addView(thumbBadge)
      bar.addView(thumbWrap)

      // Center: the classic round shutter.
      val shutter = makeShutter { captureSessionPage() }
      val shutterHolder = FrameLayout(this).apply {
        layoutParams = FrameLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP)).apply {
          gravity = Gravity.CENTER
        }
      }
      shutterHolder.addView(shutter)
      bar.addView(shutterHolder)

      // Right: «Listo» check disc (accent when enabled, dark when idle).
      doneButton = Button(this).apply {
        text = "✓"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        gravity = Gravity.CENTER
        background = doneDrawable(enabled = false)
        setTextColor(Color.parseColor("#6B7280"))
        contentDescription = BurstCapture.doneDescription(appLang, 0)
        isEnabled = false
        layoutParams = FrameLayout.LayoutParams(dp(DISC_DP), dp(DISC_DP)).apply {
          gravity = Gravity.END or Gravity.CENTER_VERTICAL
          marginEnd = dp(28)
        }
      }
      bar.addView(doneButton)
      root.addView(bar)
      bottomBar = bar
      doneButton?.setOnClickListener { finishSession() }
    } else {
      val shutter = makeShutter { captureSingle(outputPath!!) }
      val params = FrameLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP))
      params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
      params.bottomMargin = buttonBottomMargin
      shutter.layoutParams = params
      root.addView(shutter)
      bottomBar = shutter
    }
    setContentView(root)

    // Keep the shutter / LISTO above the navigation bar and display
    // cutout (gesture and 3-button navigation). The insets are added
    // to the base margins, never consumed, so children still see them.
    // The close X hangs below the status bar the same way.
    ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
      val bars = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      (bottomBar?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
        params.bottomMargin = buttonBottomMargin + bars.bottom
        params.leftMargin = bars.left
        params.rightMargin = bars.right
        bottomBar?.layoutParams = params
      }
      (closeButton?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
        params.topMargin = closeTopMargin + bars.top
        params.leftMargin = dp(16) + bars.left
        closeButton?.layoutParams = params
      }
      insets
    }

    val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
    cameraProviderFuture.addListener({
      try {
        val provider = cameraProviderFuture.get()
        // WYSIWYG 4:3: the same aspect ratio on Preview and ImageCapture
        // keeps the full-resolution 4:3 sensor frame in the saved file.
        val preview = Preview.Builder()
          .setTargetAspectRatio(AspectRatio.RATIO_4_3)
          .build().also {
          it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val capture = ImageCapture.Builder()
          .setTargetAspectRatio(AspectRatio.RATIO_4_3)
          .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
          .setJpegQuality(JPEG_QUALITY)
          .build()
        imageCapture = capture
        provider.unbindAll()
        provider.bindToLifecycle(
          this,
          CameraSelector.DEFAULT_BACK_CAMERA,
          preview,
          capture
        )
      } catch (e: Exception) {
        Logger.error("CameraX bind failed: ${e.message}")
        fail("No se pudo iniciar la cámara")
      }
    }, ContextCompat.getMainExecutor(this))
  }

  // ------------------------------------------------------------------
  // R11 S11 controls: round shutter, check «Listo», close X, thumbnail.
  // Dark style, accent #9aa4c7 only on the enabled «Listo» disc.
  // ------------------------------------------------------------------

  private fun dp(value: Int): Int =
    TypedValue.applyDimension(
      TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

  private fun circleDrawable(fill: Int): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(fill)
    }

  private fun roundedDrawable(fill: Int, radiusDp: Int): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      setColor(fill)
      cornerRadius = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, radiusDp.toFloat(), resources.displayMetrics
      )
    }

  private fun ringDrawable(): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      setColor(Color.TRANSPARENT)
      setStroke(dp(4), Color.WHITE)
    }

  private fun doneDrawable(enabled: Boolean): GradientDrawable =
    GradientDrawable().apply {
      shape = GradientDrawable.OVAL
      if (enabled) {
        setColor(Color.parseColor("#9AA4C7"))
      } else {
        setColor(Color.parseColor("#2A2E3A"))
      }
      setStroke(dp(2), if (enabled) Color.parseColor("#9AA4C7") else Color.parseColor("#4A5060"))
    }

  private fun makeCloseButton(): Button {
    val size = dp(CLOSE_DP)
    return Button(this).apply {
      text = "✕"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
      setTextColor(Color.WHITE)
      gravity = Gravity.CENTER
      background = circleDrawable(Color.parseColor("#9907080C"))
      contentDescription = BurstCapture.closeDescription(appLang)
      layoutParams = FrameLayout.LayoutParams(size, size).apply {
        gravity = Gravity.TOP or Gravity.START
        topMargin = closeTopMargin
        leftMargin = dp(16)
      }
    }
  }

  /**
   * Classic round shutter: a 76 dp touch disc with a white ring and a
   * filled inner disc that shrinks while pressed. No text.
   */
  private fun makeShutter(onTap: () -> Unit): FrameLayout {
    val wrap = FrameLayout(this)
    val ring = View(this).apply {
      background = ringDrawable()
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }
    wrap.addView(ring)
    val innerSize = dp(SHUTTER_DP) - dp(16)
    val inner = View(this).apply {
      background = circleDrawable(Color.WHITE)
      val params = FrameLayout.LayoutParams(innerSize, innerSize)
      params.gravity = Gravity.CENTER
      layoutParams = params
    }
    wrap.addView(inner)
    shutterInner = inner
    wrap.isClickable = true
    wrap.isFocusable = true
    wrap.contentDescription = BurstCapture.shutterDescription(appLang)
    wrap.setOnTouchListener { view, event ->
      when (event.action) {
        MotionEvent.ACTION_DOWN -> {
          view.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80).start()
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          view.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
      }
      false
    }
    wrap.setOnClickListener { onTap() }
    shutterTouch = wrap
    return wrap
  }

  /** Refresh «Listo» (enabled disc + count label) and the shutter state. */
  private fun refreshSessionControls() {
    val count = sessionPaths?.size ?: 0
    val enabled = BurstCapture.doneEnabled(count, busy)
    doneButton?.isEnabled = enabled
    doneButton?.background = doneDrawable(enabled)
    doneButton?.setTextColor(
      if (enabled) Color.parseColor("#07080C") else Color.parseColor("#6B7280")
    )
    doneButton?.contentDescription = BurstCapture.doneDescription(appLang, count)
    shutterTouch?.isEnabled = !busy
    shutterTouch?.alpha = if (busy) 0.5f else 1f
    shutterInner?.alpha = if (busy) 0.5f else 1f
  }

  /** Non-blocking confirmation: thumbnail of the last shot + count badge. */
  private fun updateThumb(path: String, count: Int) {
    try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(path, bounds)
      var sample = 1
      while ((bounds.outWidth / (sample * 2) >= 120 ||
          bounds.outHeight / (sample * 2) >= 120) && sample < 16
      ) sample *= 2
      val opts = BitmapFactory.Options().apply { inSampleSize = sample }
      val bitmap = BitmapFactory.decodeFile(path, opts)
      if (bitmap != null) {
        thumbView?.setImageBitmap(bitmap)
        thumbView?.visibility = View.VISIBLE
      }
      thumbBadge?.text = count.toString()
      thumbBadge?.visibility = View.VISIBLE
    } catch (_: Exception) {
    }
  }

  private fun isDirectoryReady(dir: File): Boolean {
    return try {
      dir.isDirectory || dir.mkdirs()
    } catch (_: Exception) {
      false
    }
  }

  /**
   * LocationManager only (GPS + NETWORK + FUSED on API 31+); never Play
   * services. Precise location requires FINE: without it no fix is
   * collected at all. GPS_PROVIDER fixes are always precise; any other
   * provider (NETWORK, FUSED) is accuracy-gated in [GpsLocation]:
   * precise at <= 50 m, an honest approximate write up to 500 m.
   * Indoors GPS never fixes while NETWORK/coarse fixes keep arriving:
   * without the FUSED listener and the coarse tier every such shot read
   * "none" with the switch on (the Play-build "sin señal" banner).
   */
  private fun startLocationUpdates() {
    try {
      if (locationListener != null) return
      val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
      if (!fine) return
      val lm = getSystemService(LOCATION_SERVICE) as? LocationManager ?: return
      locationManager = lm
      val listener = LocationListener { loc ->
        try {
          val fix = GpsLocation.Fix(
            latitude = loc.latitude,
            longitude = loc.longitude,
            altitude = if (loc.hasAltitude()) loc.altitude else null,
            timestampMs = loc.time,
            provider = loc.provider ?: GpsLocation.GPS_PROVIDER,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
            // Skew-free age source: the GPS stack runs ahead of the
            // wall clock on Samsung hardware (negative wallAgeMs in
            // logcat), while this stamp shares the monotonic base
            // with SystemClock.elapsedRealtimeNanos().
            elapsedRealtimeNanos = locationElapsedNanos(loc)
          )
          // Stamped on the monotonic arrival clock: GPS-stack clock
          // skew never voids the fix, and a coarse delivery never
          // evicts the usable cached one (see GpsSessionCache).
          synchronized(fixCache) {
            fixCache.offer(
              fix.provider,
              fix,
              SystemClock.elapsedRealtime(),
              System.currentTimeMillis()
            )
          }
        } catch (_: Exception) {
        }
      }
      locationListener = listener
      val providers = try { lm.allProviders } catch (_: Exception) { emptyList<String>() }
      val wanted = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
      // AOSP FUSED_PROVIDER ("fused") exists from API 31: prefer the
      // platform fusion when available instead of raw GPS-or-network.
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        providers.contains(GpsLocation.FUSED_PROVIDER)
      ) {
        wanted.add(GpsLocation.FUSED_PROVIDER)
      }
      for (provider in wanted) {
        if (!providers.contains(provider)) continue
        try {
          lm.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
        } catch (_: Exception) {
        }
      }
      try {
        Log.i(GPS_LOG_TAG, "listeners requested=" + wanted.joinToString(",") + " available=" + providers.joinToString(","))
      } catch (_: Exception) {
      }
      seedLastKnown(lm, providers)
    } catch (_: Exception) {
    }
  }

  /**
   * Refresh the cache seeds from `getLastKnownLocation` (session
   * start and every resume): after a pause mid-burst (screen off,
   * call) the listener restarts AND the seeds refresh, so the next
   * shot reads a bounded-age fix instead of a voided cache. An
   * hours-old seed never qualifies (wall sanity in [GpsLocation]).
   * Seeds every requested provider (GPS + NETWORK + FUSED on API 31+)
   * under the same precise/coarse bounds as live deliveries, so the
   * first shots already have a fix before any delivery arrives.
   */
  private fun seedLastKnown(lm: LocationManager, providers: List<String>) {
    val wanted = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) wanted.add(GpsLocation.FUSED_PROVIDER)
    for (provider in wanted) {
      try {
        if (!providers.contains(provider)) continue
        val last = lm.getLastKnownLocation(provider) ?: continue
        val fix = GpsLocation.Fix(
          latitude = last.latitude,
          longitude = last.longitude,
          altitude = if (last.hasAltitude()) last.altitude else null,
          timestampMs = last.time,
          provider = last.provider ?: provider,
          accuracyM = if (last.hasAccuracy()) last.accuracy else null,
          elapsedRealtimeNanos = locationElapsedNanos(last)
        )
        synchronized(fixCache) {
          fixCache.seed(
            fix.provider,
            fix,
            SystemClock.elapsedRealtime(),
            System.currentTimeMillis()
          )
        }
      } catch (_: Exception) {
      }
    }
  }

  /**
   * Skew-free stamp for [GpsLocation.Fix] (same monotonic base as
   * `SystemClock.elapsedRealtimeNanos()`), null when unreadable.
   */
  private fun locationElapsedNanos(loc: android.location.Location): Long? {
    return try {
      loc.elapsedRealtimeNanos
    } catch (_: Exception) {
      null
    }
  }

  private fun stopLocationUpdates() {
    try {
      val lm = locationManager
      val listener = locationListener
      if (lm != null && listener != null) {
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
      }
    } catch (_: Exception) {
    } finally {
      locationManager = null
      locationListener = null
    }
  }

  private fun currentFix(): GpsLocation.Fix? {
    return try {
      synchronized(fixCache) {
        fixCache.currentFix(SystemClock.elapsedRealtime(), System.currentTimeMillis())
      }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Per-shot GPS diagnostics under "EntropiaGps": provider, horizontal
   * accuracy, wall age and the write decision. Never logs coordinates
   * (privacy): lat/lon stay out of logcat.
   */
  private fun logShotDecision(fix: GpsLocation.Fix?, nowMs: Long, nowElapsedNanos: Long? = null) {
    try {
      val decision = GpsLocation.locationStatus(gpsEnabled, fix, nowMs, nowElapsedNanos)
      if (fix == null) {
        Log.i(GPS_LOG_TAG, "shot decision=" + decision + " provider=none")
        return
      }
      val accuracy = try {
        fix.accuracyM?.let { if (it.isFinite() && it >= 0f) kotlin.math.round(it).toString() else "unknown" } ?: "unknown"
      } catch (_: Exception) {
        "unknown"
      }
      val wallAgeMs = nowMs - fix.timestampMs
      Log.i(GPS_LOG_TAG, "shot decision=" + decision + " provider=" + fix.provider + " accuracyM=" + accuracy + " wallAgeMs=" + wallAgeMs)
    } catch (_: Exception) {
    }
  }

  override fun onStart() {
    super.onStart()
    // Re-register while still capturing with GPS on; the listener never
    // runs in the background (stopped in onPause/onStop/onDestroy, and
    // after each finished capture). Idempotent while already registered.
    if (gpsEnabled && !isFinishing) startLocationUpdates()
  }

  override fun onResume() {
    super.onResume()
    if (gpsEnabled && !isFinishing) {
      if (locationListener == null) startLocationUpdates()
      // Re-seed after any pause mid-burst: fresh last-known fixes
      // re-warm the cache even before the first live delivery.
      try {
        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager
        if (lm != null) {
          val providers = try { lm.allProviders } catch (_: Exception) { emptyList<String>() }
          seedLastKnown(lm, providers)
        }
      } catch (_: Exception) {
      }
    }
  }

  override fun onPause() {
    stopLocationUpdates()
    super.onPause()
  }

  override fun onStop() {
    stopLocationUpdates()
    super.onStop()
  }

  private fun nextSessionFile(): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val n = (sessionPaths?.size ?: 0) + 1
    return File(sessionDir, BurstCapture.sessionFileName(filePrefix, stamp, n))
  }

  private fun setBusy(value: Boolean) {
    busy = value
    if (sessionPaths != null) {
      refreshSessionControls()
    } else {
      shutterTouch?.isEnabled = !value
      shutterTouch?.alpha = if (value) 0.5f else 1f
      shutterInner?.alpha = if (value) 0.5f else 1f
    }
  }

  private fun captureSessionPage() {
    if (busy) return
    val capture = imageCapture
    if (capture == null) {
      fail("Cámara no lista")
      return
    }
    setBusy(true)
    val file = nextSessionFile()
    val output = ImageCapture.OutputFileOptions.Builder(file).build()
    capture.takePicture(
      output,
      ContextCompat.getMainExecutor(this),
      object : ImageCapture.OnImageSavedCallback {
        override fun onImageSaved(results: ImageCapture.OutputFileResults) {
          val now = System.currentTimeMillis()
          val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
          val fix = if (gpsEnabled) currentFix() else null
          logShotDecision(fix, now, nowElapsedNanos)
          if (!CameraCapture.postProcessCapture(file, gpsEnabled, fix, now)) {
            try { file.delete() } catch (_: Exception) {}
            Logger.error("CameraX session page failed post-processing")
            setBusy(false)
            return
          }
          sessionPaths?.add(file.absolutePath)
          sessionLocations?.add(GpsLocation.locationStatus(gpsEnabled, fix, now, nowElapsedNanos))
          // R6 S6: the fix behind the EXIF write (NaN = no fix).
          sessionLatitudes?.add(GpsLocation.coordOrNaN(fix?.latitude))
          sessionLongitudes?.add(GpsLocation.coordOrNaN(fix?.longitude))
          // S6 provenance: this shot's own capture time for
          // per-item captured_at (forwarded as EXTRA_TAKEN_AT).
          sessionTakenAt?.add(now)
          sessionAccuracies?.add(fix?.accuracyM?.toDouble() ?: Double.NaN)
          val count = sessionPaths?.size ?: 0
          // Non-blocking confirmation: thumbnail + count, camera stays open.
          updateThumb(file.absolutePath, count)
          setBusy(false)
        }

        override fun onError(exception: ImageCaptureException) {
          Logger.error("CameraX capture failed: ${exception.message}")
          try { file.delete() } catch (_: Exception) {}
          setBusy(false)
        }
      }
    )
  }

  private fun finishSession() {
    val paths = sessionPaths ?: arrayListOf()
    val locations = sessionLocations ?: arrayListOf()
    val latitudes = sessionLatitudes ?: arrayListOf()
    val longitudes = sessionLongitudes ?: arrayListOf()
    val takenAt = sessionTakenAt ?: arrayListOf()
    val accuracies = sessionAccuracies ?: arrayListOf()
    sessionPaths = null
    sessionLocations = null
    sessionLatitudes = null
    sessionLongitudes = null
    sessionTakenAt = null
    sessionAccuracies = null
    stopLocationUpdates()
    intent.putStringArrayListExtra(EXTRA_OUTPUT_PATHS, ArrayList(paths))
    intent.putStringArrayListExtra(EXTRA_LOCATIONS, ArrayList(locations))
    intent.putExtra(EXTRA_LATITUDES, latitudes.toDoubleArray())
    intent.putExtra(EXTRA_LONGITUDES, longitudes.toDoubleArray())
    intent.putExtra(EXTRA_TAKEN_AT, takenAt.toLongArray())
    intent.putExtra(BurstCapture.ACCURACIES_EXTRA, accuracies.toDoubleArray())
    setResult(RESULT_OK, intent)
    finish()
  }

  /** User tapped the close X: the session leaves no files behind. */
  private fun cancelCapture() {
    if (sessionPaths != null) {
      fail("Captura cancelada")
      return
    }
    stopLocationUpdates()
    intent.putExtra(EXTRA_ERROR, "Captura cancelada")
    setResult(RESULT_CANCELED, intent)
    finish()
  }

  private fun captureSingle(outputPath: String) {
    if (busy) return
    val capture = imageCapture
    if (capture == null) {
      fail("Cámara no lista")
      return
    }
    setBusy(true)
    val output = ImageCapture.OutputFileOptions.Builder(File(outputPath)).build()
    capture.takePicture(
      output,
      ContextCompat.getMainExecutor(this),
      object : ImageCapture.OnImageSavedCallback {
        override fun onImageSaved(results: ImageCapture.OutputFileResults) {
          val now = System.currentTimeMillis()
          val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
          val fix = if (gpsEnabled) currentFix() else null
          logShotDecision(fix, now, nowElapsedNanos)
          if (!CameraCapture.postProcessCapture(File(outputPath), gpsEnabled, fix, now)) {
            fail("No se pudo tomar la foto")
            return
          }
          intent.putExtra(EXTRA_LOCATION, GpsLocation.locationStatus(gpsEnabled, fix, now, nowElapsedNanos))
          // R6 S6: the fix behind the EXIF write (absent = no fix).
          if (fix != null) {
            intent.putExtra(EXTRA_LATITUDE, fix.latitude)
            intent.putExtra(EXTRA_LONGITUDE, fix.longitude)
            fix.accuracyM?.let { intent.putExtra(BurstCapture.ACCURACY_EXTRA, it.toDouble()) }
          }
          stopLocationUpdates()
          setResult(RESULT_OK, intent)
          finish()
        }

        override fun onError(exception: ImageCaptureException) {
          Logger.error("CameraX capture failed: ${exception.message}")
          fail("No se pudo tomar la foto")
        }
      }
    )
  }

  private fun fail(message: String) {
    try {
      sessionPaths?.forEach { path ->
        try { File(path).delete() } catch (_: Exception) {}
      }
    } catch (_: Exception) {
    }
    sessionPaths = null
    sessionLocations = null
    sessionLatitudes = null
    sessionLongitudes = null
    sessionTakenAt = null
    sessionAccuracies = null
    stopLocationUpdates()
    intent.putExtra(EXTRA_ERROR, message)
    setResult(RESULT_CANCELED, intent)
    finish()
  }

  override fun onDestroy() {
    // A session only survives through «Listo» or a single capture: both
    // null the pending list first. Anything still pending here (back press
    // before «Listo») leaves no files behind. Location updates stop here.
    stopLocationUpdates()
    try {
      sessionPaths?.forEach { path ->
        try { File(path).delete() } catch (_: Exception) {}
      }
    } catch (_: Exception) {
    } finally {
      sessionPaths = null
      sessionLocations = null
      sessionLatitudes = null
      sessionLongitudes = null
      sessionTakenAt = null
      sessionAccuracies = null
    }
    super.onDestroy()
  }
}
