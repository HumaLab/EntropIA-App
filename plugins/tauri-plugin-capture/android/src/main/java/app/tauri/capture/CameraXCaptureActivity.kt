package app.tauri.capture

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.graphics.drawable.GradientDrawable
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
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
 * Controls (R11, I7): a classic round shutter (white ring + filled inner
 * disc, pressed animation, 76 dp), a «Listo (n)» counter pill, a top bar
 * with a close disc, the mode pill («DOCUMENTO»/«FOTO») and the
 * destination («va a {lote}» when the batch name reaches the activity),
 * and the last-shot thumbnail with a vector trash disc (I7 S10: the
 * 🗑 emoji glyph is gone). I7 armed delete: the first trash tap shows
 * a pill («¿Eliminar la última toma? (N s)» + «Sí, eliminar» + a
 * draining progress) that auto-disarms after 5 s; the second tap
 * inside the window deletes the last shot. Dark style always (S13),
 * accent #9aa4c7 used sparingly (the mode pill, the enabled «Listo»
 * pill). Accessibility labels follow the app language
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

    /**
     * R14 S7 in-camera delete: trash-disc touch target (≥ 48 dp) and
     * the armed-confirm window (single source: [CameraChrome]). The
     * first tap shows the armed pill; the second tap inside the window
     * deletes, anything else disarms back to the trash disc.
     */
    const val DELETE_TOUCH_DP = 48

    /**
     * I7 S12 top bar: batch destination («va a {lote}»). Optional —
     * blank or absent shows only the mode pill (see readBatchName).
     */
    const val EXTRA_BATCH_NAME = "batch_name"

    /** `onSaveInstanceState` mode flag: true while a session is active. */
    const val KEY_STATE_SESSION = "capture_state_session"

    /** `onSaveInstanceState` fallback for the single-shot output path. */
    const val KEY_STATE_SINGLE_PATH = "capture_state_single_path"

    /** `onSaveInstanceState` carry-over of the last capture failure. */
    const val KEY_STATE_LAST_ERROR = "capture_state_last_error"

    /** User-facing capture failure (`EXTRA_ERROR`, never a new contract). */
    const val CAPTURE_FAILED_MESSAGE = "No se pudo tomar la foto"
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
  private var topBar: View? = null
  private var closeButton: ImageButton? = null
  // I7 S10/S12 in-camera delete: vector trash disc next to the
  // thumbnail (two taps: arm the pill, then delete the last shot
  // only). Window state lives in the pure [CameraChrome]; the ticker
  // refreshes the pill countdown/progress and closes it at zero.
  private var deleteButton: ImageButton? = null
  private val deleteChrome = CameraChrome()
  private val armHandler = Handler(Looper.getMainLooper())
  private var armTicker: Runnable? = null
  private var armPill: View? = null
  private var armLabel: TextView? = null
  private var armProgress: ProgressBar? = null
  private var busy = false
  private var cameraProvider: ProcessCameraProvider? = null
  private var singleOutputPath: String? = null
  // Last capture failure carried to an empty session finish (P2): a
  // failed shot with no prior shots fails the activity at once, so
  // this only fires on the unreachable empty-finish path below.
  private var lastCaptureError: String? = null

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
    // Location updates start inside each branch below, after a saved
    // session snapshot (process death) can still correct gpsEnabled.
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
      // Process-death recreation: the framework keeps the starting
      // intent, but the taken shots only survive in the saved bundle.
      // Adopt them (files untouched) before anything starts listening.
      restoreSessionState(savedInstanceState, dir)
      if (gpsEnabled) startLocationUpdates()
    } else if (outputPath.isNullOrEmpty()) {
      // The starting intent survives process death; the saved path is
      // only a fallback before failing like before.
      val restoredSingle = savedInstanceState?.getString(KEY_STATE_SINGLE_PATH)
      if (restoredSingle.isNullOrEmpty()) {
        fail("Falta la ruta de salida")
        return
      }
      singleOutputPath = restoredSingle
      if (gpsEnabled) startLocationUpdates()
    } else {
      singleOutputPath = outputPath
      if (gpsEnabled) startLocationUpdates()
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
    val batchName = intent.getStringExtra(EXTRA_BATCH_NAME)
    if (session) {
      // I7 S12 top bar: close on the left edge, centered mode pill +
      // destination («va a {lote}» when the batch name reaches the
      // activity), over the preview.
      topBar = makeTopBar(
        photo = filePrefix == BurstCapture.PHOTO_PREFIX,
        batchName = batchName
      )
      root.addView(topBar)
    } else {
      root.addView(closeButton)
    }

    if (session) {
      // I7 bottom stack: the armed-delete pill above the button bar so
      // both ride above the navigation bar through one inset margin.
      // The row stays a FrameLayout, not a horizontal LinearLayout, so
      // the shutter sits at the exact horizontal center whatever the
      // side controls measure (thumbnail on the left, «Listo» right).
      val bottomWrap = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val params = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.MATCH_PARENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.bottomMargin = buttonBottomMargin
        layoutParams = params
      }
      armPill = makeArmPill().apply { visibility = View.GONE }
      bottomWrap.addView(armPill)
      val bar = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT
        )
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

      // I7 S10/S12 in-camera delete: a vector trash disc over the
      // thumbnail's leading edge (48 dp touch target, WindowInsets-safe
      // inside the bar). First tap arms the pill above the bar, the
      // second tap deletes the last shot; visible only with ≥ 1 shot.
      deleteButton = makeDeleteButton().apply {
        setOnClickListener { onDeleteTapped() }
      }
      bar.addView(deleteButton)

      // Center: the classic round shutter.
      val shutter = makeShutter { captureSessionPage() }
      val shutterHolder = FrameLayout(this).apply {
        layoutParams = FrameLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP)).apply {
          gravity = Gravity.CENTER
        }
      }
      shutterHolder.addView(shutter)
      bar.addView(shutterHolder)

      // Right: «Listo (n)» counter pill (accent when enabled, dark idle).
      // I8 (d): same case and style disabled («Listo (0)») as enabled —
      // never all-caps in either state (see refreshSessionControls).
      doneButton = Button(this).apply {
        text = BurstCapture.doneDescription(appLang, 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        gravity = Gravity.CENTER
        background = doneDrawable(enabled = false)
        setTextColor(Color.parseColor("#6B7280"))
        contentDescription = BurstCapture.doneDescription(appLang, 0)
        isEnabled = false
        minWidth = dp(80)
        layoutParams = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT, dp(DISC_DP)
        ).apply {
          gravity = Gravity.END or Gravity.CENTER_VERTICAL
          marginEnd = dp(28)
        }
      }
      bar.addView(doneButton)
      bottomWrap.addView(bar)
      root.addView(bottomWrap)
      bottomBar = bottomWrap
      doneButton?.setOnClickListener { finishSession() }
    } else {
      val shutter = makeShutter {
        val path = singleOutputPath
        if (path.isNullOrEmpty()) fail("Falta la ruta de salida") else captureSingle(path)
      }
      val params = FrameLayout.LayoutParams(dp(SHUTTER_DP), dp(SHUTTER_DP))
      params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
      params.bottomMargin = buttonBottomMargin
      shutter.layoutParams = params
      root.addView(shutter)
      bottomBar = shutter
    }
    setContentView(root)

    // S13 the camera is always dark: light icons on both system bars
    // whatever the system night mode is (L10 left dark-on-dark bars).
    try {
      val controller = WindowCompat.getInsetsController(window, window.decorView)
      controller.isAppearanceLightStatusBars = false
      controller.isAppearanceLightNavigationBars = false
    } catch (_: Exception) {
    }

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
      val top = topBar
      if (top != null) {
        (top.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
          params.topMargin = closeTopMargin + bars.top
          params.leftMargin = bars.left
          params.rightMargin = bars.right
          top.layoutParams = params
        }
      } else {
        (closeButton?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
          params.topMargin = closeTopMargin + bars.top
          params.leftMargin = dp(16) + bars.left
          closeButton?.layoutParams = params
        }
      }
      insets
    }

    // Restored mid-burst session (process death): the thumbnail and
    // «Listo» reflect the adopted shots right away. A fresh session has
    // no shots yet, so this is a no-op for it.
    val restoredShots = sessionPaths?.size ?: 0
    if (restoredShots > 0) {
      refreshSessionControls()
      val lastRestored = sessionPaths?.lastOrNull()
      if (lastRestored != null) updateThumb(lastRestored, restoredShots)
    }

    val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
    cameraProviderFuture.addListener({
      try {
        val provider = cameraProviderFuture.get()
        if (isFinishing || isDestroyed) {
          try { provider.unbindAll() } catch (_: Exception) {}
          return@addListener
        }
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
        // Point new captures at the current display rotation so the
        // EXIF orientation stays correct in both orientations.
        syncCaptureRotation()
        cameraProvider = provider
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

  private fun makeCloseButton(): ImageButton {
    // I7 S10 vector X (24 grid, 1.75 stroke, round caps — the artboard
    // symbol); TalkBack reads the content description, never a glyph.
    val size = dp(CLOSE_DP)
    return ImageButton(this).apply {
      setImageResource(R.drawable.ic_cam_close)
      scaleType = ImageView.ScaleType.FIT_CENTER
      setPadding(dp(12), dp(12), dp(12), dp(12))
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
   * I7 S12 top bar: the close disc on the left edge, the mode pill
   * («DOCUMENTO»/«FOTO») centered with the destination («va a {lote}»
   * under it, gone when the batch name never reached the activity).
   * A right spacer the size of the close disc keeps the mode centered;
   * a long batch name ellipsizes without pushing the pill off-center.
   * Always dark (S13). Touch targets stay ≥ 48 dp (CLOSE_DP).
   */
  private fun makeTopBar(photo: Boolean, batchName: String?): LinearLayout {
    val bar = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(12), dp(10), dp(12), dp(6))
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        topMargin = closeTopMargin
      }
    }
    // Left edge: the close disc (re-seated from its single-shot
    // FrameLayout params into this row).
    closeButton?.let {
      it.layoutParams = LinearLayout.LayoutParams(dp(CLOSE_DP), dp(CLOSE_DP))
      bar.addView(it)
    }
    // Center: mode pill with the destination under it.
    val center = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      gravity = Gravity.CENTER
      layoutParams = LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
      )
    }
    val mode = TextView(this).apply {
      text = BurstCapture.modeLabel(appLang, photo)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.DEFAULT_BOLD
      setLetterSpacing(0.08f)
      setTextColor(Color.parseColor("#0A0C12"))
      background = roundedDrawable(Color.parseColor("#9AA4C7"), 6)
      setPadding(dp(10), dp(5), dp(10), dp(5))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        gravity = Gravity.CENTER_HORIZONTAL
      }
    }
    center.addView(mode)
    val dest = BurstCapture.destinationLabel(appLang, batchName)
    val destView = TextView(this).apply {
      text = dest
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      setTextColor(Color.parseColor("#D5DCE8"))
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      gravity = Gravity.CENTER
      visibility = if (dest == null) View.GONE else View.VISIBLE
      setPadding(0, dp(2), 0, 0)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
    }
    center.addView(destView)
    bar.addView(center)
    // Right spacer: balances the close disc so the mode stays centered.
    bar.addView(View(this).apply {
      visibility = View.INVISIBLE
      layoutParams = LinearLayout.LayoutParams(dp(CLOSE_DP), dp(CLOSE_DP))
    })
    return bar
  }

  /**
   * I7 S10/S12 armed pill: vector trash + the question with its
   * visible countdown («¿Eliminar la última toma? (5 s)») + the
   * explicit «Sí, eliminar» action over a draining progress.
   */
  private fun makeArmPill(): LinearLayout {
    val pill = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = roundedDrawable(Color.parseColor("#3A1116"), 10).apply {
        setStroke(dp(1), Color.parseColor("#EC8F9B"))
      }
      setPadding(dp(12), dp(6), dp(8), dp(6))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        marginStart = dp(12)
        marginEnd = dp(12)
        bottomMargin = dp(6)
      }
    }
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
    }
    val icon = ImageView(this).apply {
      setImageResource(R.drawable.ic_cam_trash)
      layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
    }
    row.addView(icon)
    armLabel = TextView(this).apply {
      text = BurstCapture.armedDeleteLabel(appLang, CameraChrome.ARM_TIMEOUT_MS.toInt() / 1000)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      setTextColor(Color.parseColor("#FFDFE3"))
      setPadding(dp(8), 0, dp(8), 0)
      layoutParams = LinearLayout.LayoutParams(
        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
      )
    }
    row.addView(armLabel)
    val confirm = Button(this).apply {
      text = BurstCapture.confirmDeleteLabel(appLang)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      typeface = Typeface.DEFAULT_BOLD
      isAllCaps = false
      setTextColor(Color.WHITE)
      background = roundedDrawable(Color.parseColor("#B3261E"), 8)
      contentDescription = BurstCapture.confirmDeleteLabel(appLang)
      minWidth = dp(96)
      minHeight = dp(48)
      setPadding(dp(12), dp(8), dp(12), dp(8))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
      )
      setOnClickListener { deleteLastShot() }
    }
    row.addView(confirm)
    pill.addView(row)
    armProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
      max = 1000
      progress = 1000
      progressTintList = ColorStateList.valueOf(Color.parseColor("#EC8F9B"))
      progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#00000000"))
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(4)
      )
    }
    pill.addView(armProgress)
    return pill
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

  /**
   * Refresh «Listo (n)» (enabled pill + count), the shutter state
   * and the delete disc (visible/enabled only with ≥ 1 confirmed
   * shot and no capture in flight; arming never survives a capture or
   * an empty session).
   */
  private fun refreshSessionControls() {
    val count = sessionPaths?.size ?: 0
    val enabled = BurstCapture.doneEnabled(count, busy)
    doneButton?.isEnabled = enabled
    doneButton?.background = doneDrawable(enabled)
    doneButton?.setTextColor(
      if (enabled) Color.parseColor("#07080C") else Color.parseColor("#6B7280")
    )
    val doneLabel = BurstCapture.doneDescription(appLang, count)
    doneButton?.text = doneLabel
    doneButton?.contentDescription = doneLabel
    shutterTouch?.isEnabled = !busy
    shutterTouch?.alpha = if (busy) 0.5f else 1f
    shutterInner?.alpha = if (busy) 0.5f else 1f
    if (busy || count == 0) disarmDelete()
    val deleteOn = BurstCapture.deleteEnabled(count, busy)
    deleteButton?.visibility = if (count > 0) View.VISIBLE else View.INVISIBLE
    deleteButton?.isEnabled = deleteOn
    deleteButton?.alpha = if (deleteOn) 1f else 0.5f
    // I7 the armed pill only answers while its window is open: a
    // capture or an empty session closes it above; an expired ticker
    // closes it below.
    armPill?.visibility =
      if (deleteChrome.isArmed() && deleteOn) View.VISIBLE else View.GONE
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

  /** Hide the thumbnail + badge: no confirmed shot to show. */
  private fun clearThumb() {
    thumbView?.setImageDrawable(null)
    thumbView?.visibility = View.INVISIBLE
    thumbBadge?.visibility = View.GONE
  }

  /**
   * I7 S10 vector trash disc next to the session thumbnail (same
   * dark-disc style as the close disc, 48 dp touch target). It answers
   * through its content description («Eliminar última»/«Delete last»);
   * while armed a second tap confirms the delete.
   */
  private fun makeDeleteButton(): ImageButton {
    val size = dp(DELETE_TOUCH_DP)
    return ImageButton(this).apply {
      setImageResource(R.drawable.ic_cam_trash)
      scaleType = ImageView.ScaleType.FIT_CENTER
      setPadding(dp(12), dp(12), dp(12), dp(12))
      background = circleDrawable(Color.parseColor("#9907080C"))
      contentDescription = BurstCapture.deleteDescription(appLang)
      visibility = View.INVISIBLE
      isEnabled = false
      layoutParams = FrameLayout.LayoutParams(size, size).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        marginStart = dp(28)
      }
    }
  }

  /**
   * I7 delete tap: ignored while a shot is still being written
   * (`busy`) or with no shots. The first tap arms the pill, the
   * second tap inside the window deletes the last shot.
   */
  private fun onDeleteTapped() {
    if (busy || (sessionPaths?.size ?: 0) == 0) return
    if (deleteChrome.isArmed()) deleteLastShot() else armDelete()
  }

  /** First tap: show the pill with its countdown + progress. */
  private fun armDelete() {
    deleteChrome.arm()
    armPill?.visibility = View.VISIBLE
    refreshArmPill(System.currentTimeMillis())
    scheduleArmTick()
  }

  /** Ticker: refresh the countdown/progress, disarm at zero. */
  private fun scheduleArmTick() {
    armTicker?.let { armHandler.removeCallbacks(it) }
    val tick = object : Runnable {
      override fun run() {
        val now = System.currentTimeMillis()
        if (!deleteChrome.isArmed(now)) {
          disarmDelete()
          return
        }
        refreshArmPill(now)
        armHandler.postDelayed(this, 250L)
      }
    }
    armTicker = tick
    armHandler.postDelayed(tick, 250L)
  }

  /** Countdown label + draining progress for the current window. */
  private fun refreshArmPill(nowMs: Long) {
    armLabel?.text =
      BurstCapture.armedDeleteLabel(appLang, deleteChrome.remainingSeconds(nowMs))
    armProgress?.progress = (deleteChrome.progress(nowMs) * 1000f).toInt()
  }

  /** Back to the trash disc (timeout, capture start, empty session). */
  private fun disarmDelete() {
    armTicker?.let { armHandler.removeCallbacks(it) }
    armTicker = null
    deleteChrome.disarm()
    armPill?.visibility = View.GONE
  }

  /**
   * R14 S7 confirmed delete: drops the LAST entry from `sessionPaths`
   * and every parallel list in lockstep ([BurstCapture.removeLastShot]),
   * best-effort `File.delete()` (logged on failure), then refreshes the
   * thumbnail (new last shot, or hidden at zero), the badge and the
   * «Listo (n)» label/enabled state. Earlier shots are untouched; the
   * store, auto-correct and auto-OCR only start at «Listo» in JS, so
   * they never see the removed shot.
   */
  private fun deleteLastShot() {
    val paths = sessionPaths ?: return
    val locations = sessionLocations ?: return
    val latitudes = sessionLatitudes ?: return
    val longitudes = sessionLongitudes ?: return
    val takenAt = sessionTakenAt ?: return
    val accuracies = sessionAccuracies ?: return
    if (busy || paths.isEmpty()) return
    val removed = BurstCapture.removeLastShot(
      paths, locations, latitudes, longitudes, takenAt, accuracies
    ) ?: return
    try {
      if (!File(removed).delete()) {
        Logger.error("In-camera delete: could not delete shot file")
      }
    } catch (e: Exception) {
      Logger.error("In-camera delete failed: ${e.message}")
    }
    disarmDelete()
    val count = paths.size
    if (count > 0) {
      updateThumb(paths.last(), count)
    } else {
      clearThumb()
    }
    refreshSessionControls()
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

  /**
   * Rotation no longer recreates the activity (`configChanges` in the
   * manifest): the gravity-based UI adapts on its own and only new
   * captures need the current display rotation for a correct EXIF
   * orientation. The session lists stay in memory untouched.
   */
  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    syncCaptureRotation()
  }

  /** Current display rotation into the capture use case (EXIF stays true). */
  private fun syncCaptureRotation() {
    try {
      val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        display?.rotation ?: return
      } else {
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.rotation
      }
      imageCapture?.targetRotation = rotation
    } catch (_: Exception) {
    }
  }

  /**
   * P2 teardown (S6-S7): unbind use cases before `finish()`. Tearing
   * the activity down while CameraX still streams into the Preview
   * surface is what logged `BufferQueue has been abandoned` and
   * CameraDeviceClient notifyError 4/5 on every session finish
   * (logcat-1128 lines 113881-114108). Idempotent, main-thread only,
   * like every caller.
   */
  private fun teardownCamera() {
    try {
      cameraProvider?.unbindAll()
    } catch (_: Exception) {
    } finally {
      cameraProvider = null
      imageCapture = null
    }
  }

  /**
   * P1 rotation defect (S6-S7): persist the session (directory, prefix,
   * taken shots and their per-shot reports) for process death. The
   * payload is the pure [CaptureSessionState] snapshot; already-written
   * files are never touched here.
   */
  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    try {
      val paths = sessionPaths
      if (paths != null) {
        outState.putBoolean(KEY_STATE_SESSION, true)
        outState.putString(CaptureSessionState.KEY_DIR, sessionDir?.absolutePath.orEmpty())
        outState.putString(CaptureSessionState.KEY_PREFIX, filePrefix)
        outState.putStringArrayList(CaptureSessionState.KEY_PATHS, ArrayList(paths))
        outState.putStringArrayList(CaptureSessionState.KEY_LOCATIONS, ArrayList(sessionLocations.orEmpty()))
        outState.putDoubleArray(CaptureSessionState.KEY_LATITUDES, sessionLatitudes.orEmpty().toDoubleArray())
        outState.putDoubleArray(CaptureSessionState.KEY_LONGITUDES, sessionLongitudes.orEmpty().toDoubleArray())
        outState.putLongArray(CaptureSessionState.KEY_TAKEN_AT, sessionTakenAt.orEmpty().toLongArray())
        outState.putDoubleArray(CaptureSessionState.KEY_ACCURACIES, sessionAccuracies.orEmpty().toDoubleArray())
        outState.putBoolean(CaptureSessionState.KEY_GPS, gpsEnabled)
        if (appLang != null) outState.putString(CaptureSessionState.KEY_LANG, appLang)
        if (lastCaptureError != null) outState.putString(KEY_STATE_LAST_ERROR, lastCaptureError)
      } else {
        outState.putBoolean(KEY_STATE_SESSION, false)
        if (singleOutputPath != null) outState.putString(KEY_STATE_SINGLE_PATH, singleOutputPath)
      }
    } catch (_: Exception) {
    }
  }

  /**
   * Adopts a [CaptureSessionState] snapshot saved by
   * [onSaveInstanceState] (same directory only). Corrupt or foreign
   * snapshots restart the session fresh; already-captured files are
   * never deleted on recreation — an orphaned file simply stays out of
   * the new report.
   */
  private fun restoreSessionState(saved: Bundle?, dir: File) {
    if (saved == null) return
    if (!saved.getBoolean(KEY_STATE_SESSION, false)) return
    val map = HashMap<String, Any?>(CaptureSessionState.BUNDLE_KEYS.size)
    for (key in CaptureSessionState.BUNDLE_KEYS) {
      if (saved.containsKey(key)) map[key] = saved.get(key)
    }
    val snapshot = try {
      CaptureSessionState.fromMap(map)
    } catch (_: Exception) {
      null
    }
    if (snapshot == null || snapshot.sessionDirPath != dir.absolutePath) return
    filePrefix = snapshot.filePrefix
    gpsEnabled = snapshot.gpsEnabled
    appLang = snapshot.appLang?.takeIf { it == "es" || it == "en" }
    sessionPaths = ArrayList(snapshot.paths)
    sessionLocations = ArrayList(snapshot.locations)
    sessionLatitudes = ArrayList(snapshot.latitudes)
    sessionLongitudes = ArrayList(snapshot.longitudes)
    sessionTakenAt = ArrayList(snapshot.takenAt)
    sessionAccuracies = ArrayList(snapshot.accuracies)
    lastCaptureError = saved.getString(KEY_STATE_LAST_ERROR)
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
          // Nothing captured yet: surface the real failure to the
          // caller (EXTRA_ERROR) instead of leaving an idle camera
          // open. With prior shots the session keeps them and stays
          // open; the error is remembered for an empty finish below.
          if ((sessionPaths?.size ?: 0) == 0) {
            fail(CAPTURE_FAILED_MESSAGE)
          } else {
            lastCaptureError = CAPTURE_FAILED_MESSAGE
            setBusy(false)
          }
        }
      }
    )
  }

  private fun finishSession() {
    val paths = sessionPaths ?: arrayListOf()
    // Unreachable through the UI («Listo» needs a shot), but an empty
    // success would only resolve to a downstream rejection: report the
    // recorded capture failure when there is one.
    if (paths.isEmpty()) {
      val error = lastCaptureError
      if (error != null) {
        fail(error)
        return
      }
    }
    teardownCamera()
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
    teardownCamera()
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
            fail(CAPTURE_FAILED_MESSAGE)
            return
          }
          intent.putExtra(EXTRA_LOCATION, GpsLocation.locationStatus(gpsEnabled, fix, now, nowElapsedNanos))
          // R6 S6: the fix behind the EXIF write (absent = no fix).
          if (fix != null) {
            intent.putExtra(EXTRA_LATITUDE, fix.latitude)
            intent.putExtra(EXTRA_LONGITUDE, fix.longitude)
            fix.accuracyM?.let { intent.putExtra(BurstCapture.ACCURACY_EXTRA, it.toDouble()) }
          }
          teardownCamera()
          stopLocationUpdates()
          setResult(RESULT_OK, intent)
          finish()
        }

        override fun onError(exception: ImageCaptureException) {
          // Real capture failure reaches the caller (EXTRA_ERROR)
          // instead of only the logcat.
          Logger.error("CameraX capture failed: ${exception.message}")
          fail(CAPTURE_FAILED_MESSAGE)
        }
      }
    )
  }

  private fun fail(message: String) {
    // Same teardown as a clean finish: unbind before the result.
    teardownCamera()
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
    armTicker?.let { armHandler.removeCallbacks(it) }
    armTicker = null
    // A session only survives through «Listo» or a single capture: both
    // null the pending list first. Anything still pending here (back press
    // before «Listo») leaves no files behind. Location updates stop here.
    teardownCamera()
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
