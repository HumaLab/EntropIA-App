package app.tauri.capture

import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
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
 * In-app CameraX capture (T3, S2c/S2d).
 *
 * Single still (T4): [EXTRA_OUTPUT_PATH] receives one JPEG.
 * Document session (T3): [EXTRA_SESSION] with [EXTRA_OUTPUT_DIR] captures
 * pages in a row; «Listo» ends the session and [EXTRA_OUTPUT_PATHS] returns
 * every captured path. Cancelling a session deletes its files.
 *
 * Back camera, maximum sensor resolution capped at 100 MP (contract v1),
 * JPEG quality 90 (phase-0 pending item), no location metadata ever.
 *
 * What you see is what is saved: both Preview and ImageCapture run at
 * 4:3 (`AspectRatio.RATIO_4_3`) with `PreviewView.ScaleType.FIT_CENTER`,
 * so the 20:9 screen letterboxes instead of center-cropping. The saved
 * file keeps the full-resolution 4:3 sensor frame (never cropped).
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
    // R6 S6 fix coordinates: single-capture `latitude`/`longitude`
    // doubles (present only when the fix was written), session
    // `latitudes`/`longitudes` double arrays parallel to `paths`
    // (`Double.NaN` = no fix, see `GpsLocation`).
    const val EXTRA_LATITUDE = "latitude"
    const val EXTRA_LONGITUDE = "longitude"
    const val EXTRA_LATITUDES = "latitudes"
    const val EXTRA_LONGITUDES = "longitudes"

    /** JPEG quality for every capture (phase-0 pending item: ~90). */
    const val JPEG_QUALITY = 90
  }

  private var imageCapture: ImageCapture? = null
  private var sessionDir: File? = null
  private var sessionPaths: ArrayList<String>? = null
  private var sessionLocations: ArrayList<String>? = null
  private var sessionLatitudes: ArrayList<Double>? = null
  private var sessionLongitudes: ArrayList<Double>? = null
  private var gpsEnabled = false
  private var locationManager: LocationManager? = null
  private var locationListener: LocationListener? = null
  private val latestFixes = mutableMapOf<String, GpsLocation.Fix>()
  private var shutter: Button? = null
  private var doneButton: Button? = null
  private var counter: TextView? = null
  private var bottomBar: View? = null
  private var busy = false

  /** Base offsets (px) before the system-bar / cutout insets are added. */
  private var buttonBottomMargin = 64
  private var counterTopMargin = 48

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // Draw edge-to-edge (enforced on Android 16): the button bar is
    // lifted above the navigation bar by the insets listener below.
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val session = intent.getBooleanExtra(EXTRA_SESSION, false)
    val outputPath = intent.getStringExtra(EXTRA_OUTPUT_PATH)
    val outputDir = intent.getStringExtra(EXTRA_OUTPUT_DIR)
    gpsEnabled = intent.getBooleanExtra(EXTRA_GPS_ENABLED, false)
    if (gpsEnabled) startLocationUpdates()
    if (session) {
      if (outputDir.isNullOrEmpty()) {
        fail("Falta la carpeta de salida")
        return
      }
      val dir = File(outputDir)
      if (!dir.isDirectory && !dir.mkdirs()) {
        fail("No se pudo crear la carpeta de salida")
        return
      }
      sessionDir = dir
      sessionPaths = arrayListOf()
      sessionLocations = arrayListOf()
      sessionLatitudes = arrayListOf()
      sessionLongitudes = arrayListOf()
    } else if (outputPath.isNullOrEmpty()) {
      fail("Falta la ruta de salida")
      return
    }

    val root = FrameLayout(this)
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

    if (session) {
      counter = TextView(this).apply {
        text = sessionLabel(0)
        val params = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.topMargin = counterTopMargin
        layoutParams = params
      }
      root.addView(counter)

      val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        val params = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.MATCH_PARENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.bottomMargin = buttonBottomMargin
        layoutParams = params
      }
      shutter = Button(this).apply { text = "Capturar" }
      doneButton = Button(this).apply {
        text = sessionLabel(0)
        isEnabled = false
      }
      row.addView(shutter)
      row.addView(doneButton)
      root.addView(row)
      bottomBar = row
      shutter?.setOnClickListener { captureSessionPage() }
      doneButton?.setOnClickListener { finishSession() }
    } else {
      shutter = Button(this).apply {
        text = "Capturar"
        val params = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT,
          FrameLayout.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.bottomMargin = buttonBottomMargin
        layoutParams = params
      }
      bottomBar = shutter
      root.addView(shutter)
      shutter?.setOnClickListener { captureSingle(outputPath!!) }
    }
    setContentView(root)

    // Keep CAPTURAR / LISTO above the navigation bar and display
    // cutout (gesture and 3-button navigation). The insets are added
    // to the base margins, never consumed, so children still see them.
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
      (counter?.layoutParams as? FrameLayout.LayoutParams)?.let { params ->
        params.topMargin = counterTopMargin + bars.top
        counter?.layoutParams = params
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

  /**
   * LocationManager only (GPS + NETWORK); never Play services.
   * Precise location requires FINE: without it no fix is accepted.
   * GPS_PROVIDER fixes are always precise; any other provider only
   * counts when its accuracy is ≤ 50 m (see [GpsLocation.isUsableFix]).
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
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else null
          )
          synchronized(latestFixes) { latestFixes[fix.provider] = fix }
        } catch (_: Exception) {
        }
      }
      locationListener = listener
      val providers = try { lm.allProviders } catch (_: Exception) { emptyList<String>() }
      if (providers.contains(LocationManager.GPS_PROVIDER)) {
        try {
          lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        } catch (_: Exception) {
        }
      }
      if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
        try {
          lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
        } catch (_: Exception) {
        }
      }
      for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        try {
          if (!providers.contains(provider)) continue
          val last = lm.getLastKnownLocation(provider) ?: continue
          val fix = GpsLocation.Fix(
            latitude = last.latitude,
            longitude = last.longitude,
            altitude = if (last.hasAltitude()) last.altitude else null,
            timestampMs = last.time,
            provider = last.provider ?: provider,
            accuracyM = if (last.hasAccuracy()) last.accuracy else null
          )
          synchronized(latestFixes) {
            val prev = latestFixes[fix.provider]
            if (prev == null || fix.timestampMs > prev.timestampMs) latestFixes[fix.provider] = fix
          }
        } catch (_: Exception) {
        }
      }
    } catch (_: Exception) {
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
      val snapshot = synchronized(latestFixes) { latestFixes.values.toList() }
      GpsLocation.chooseUsableFix(System.currentTimeMillis(), snapshot)
    } catch (_: Exception) {
      null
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
    if (gpsEnabled && !isFinishing && locationListener == null) startLocationUpdates()
  }

  override fun onPause() {
    stopLocationUpdates()
    super.onPause()
  }

  override fun onStop() {
    stopLocationUpdates()
    super.onStop()
  }

  private fun sessionLabel(count: Int): String = "Listo ($count)"

  private fun nextSessionFile(): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val n = (sessionPaths?.size ?: 0) + 1
    return File(sessionDir, "doc-$stamp-${n.toString().padStart(3, '0')}.jpg")
  }

  private fun setBusy(value: Boolean) {
    busy = value
    shutter?.isEnabled = !value
    doneButton?.isEnabled = !value && (sessionPaths?.isNotEmpty() == true)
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
          val fix = if (gpsEnabled) currentFix() else null
          if (!CameraCapture.postProcessCapture(file, gpsEnabled, fix, now)) {
            try { file.delete() } catch (_: Exception) {}
            Logger.error("CameraX session page failed post-processing")
            setBusy(false)
            return
          }
          sessionPaths?.add(file.absolutePath)
          sessionLocations?.add(GpsLocation.locationStatus(gpsEnabled, fix, now))
          // R6 S6: the fix behind the EXIF write (NaN = no fix).
          sessionLatitudes?.add(GpsLocation.coordOrNaN(fix?.latitude))
          sessionLongitudes?.add(GpsLocation.coordOrNaN(fix?.longitude))
          val count = sessionPaths?.size ?: 0
          counter?.text = sessionLabel(count)
          doneButton?.text = sessionLabel(count)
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
    sessionPaths = null
    sessionLocations = null
    sessionLatitudes = null
    sessionLongitudes = null
    stopLocationUpdates()
    intent.putStringArrayListExtra(EXTRA_OUTPUT_PATHS, ArrayList(paths))
    intent.putStringArrayListExtra(EXTRA_LOCATIONS, ArrayList(locations))
    intent.putExtra(EXTRA_LATITUDES, latitudes.toDoubleArray())
    intent.putExtra(EXTRA_LONGITUDES, longitudes.toDoubleArray())
    setResult(RESULT_OK, intent)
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
          val fix = if (gpsEnabled) currentFix() else null
          if (!CameraCapture.postProcessCapture(File(outputPath), gpsEnabled, fix, now)) {
            fail("No se pudo tomar la foto")
            return
          }
          intent.putExtra(EXTRA_LOCATION, GpsLocation.locationStatus(gpsEnabled, fix, now))
          // R6 S6: the fix behind the EXIF write (absent = no fix).
          if (fix != null) {
            intent.putExtra(EXTRA_LATITUDE, fix.latitude)
            intent.putExtra(EXTRA_LONGITUDE, fix.longitude)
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
    }
    super.onDestroy()
  }
}
