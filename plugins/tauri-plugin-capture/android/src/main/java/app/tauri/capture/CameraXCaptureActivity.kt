package app.tauri.capture

import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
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
 */
class CameraXCaptureActivity : AppCompatActivity() {
  companion object {
    const val EXTRA_OUTPUT_PATH = "output_path"
    const val EXTRA_OUTPUT_PATHS = "output_paths"
    const val EXTRA_OUTPUT_DIR = "output_dir"
    const val EXTRA_SESSION = "session"
    const val EXTRA_ERROR = "error"

    /** JPEG quality for every capture (phase-0 pending item: ~90). */
    const val JPEG_QUALITY = 90
  }

  private var imageCapture: ImageCapture? = null
  private var sessionDir: File? = null
  private var sessionPaths: ArrayList<String>? = null
  private var shutter: Button? = null
  private var doneButton: Button? = null
  private var counter: TextView? = null
  private var busy = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val session = intent.getBooleanExtra(EXTRA_SESSION, false)
    val outputPath = intent.getStringExtra(EXTRA_OUTPUT_PATH)
    val outputDir = intent.getStringExtra(EXTRA_OUTPUT_DIR)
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
    } else if (outputPath.isNullOrEmpty()) {
      fail("Falta la ruta de salida")
      return
    }

    val root = FrameLayout(this)
    val previewView = PreviewView(this).apply {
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
        params.topMargin = 48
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
        params.bottomMargin = 64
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
        params.bottomMargin = 64
        layoutParams = params
      }
      root.addView(shutter)
      shutter?.setOnClickListener { captureSingle(outputPath!!) }
    }
    setContentView(root)

    val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
    cameraProviderFuture.addListener({
      try {
        val provider = cameraProviderFuture.get()
        val preview = Preview.Builder().build().also {
          it.setSurfaceProvider(previewView.surfaceProvider)
        }
        val capture = ImageCapture.Builder()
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
          if (!CameraCapture.postProcessCapture(file)) {
            try { file.delete() } catch (_: Exception) {}
            Logger.error("CameraX session page failed post-processing")
            setBusy(false)
            return
          }
          sessionPaths?.add(file.absolutePath)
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
    sessionPaths = null
    intent.putStringArrayListExtra(EXTRA_OUTPUT_PATHS, ArrayList(paths))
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
          if (!CameraCapture.postProcessCapture(File(outputPath))) {
            fail("No se pudo tomar la foto")
            return
          }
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
    intent.putExtra(EXTRA_ERROR, message)
    setResult(RESULT_CANCELED, intent)
    finish()
  }

  override fun onDestroy() {
    // A session only survives through «Listo» or a single capture: both
    // null the pending list first. Anything still pending here (back press
    // before «Listo») leaves no files behind.
    try {
      sessionPaths?.forEach { path ->
        try { File(path).delete() } catch (_: Exception) {}
      }
    } catch (_: Exception) {
    } finally {
      sessionPaths = null
    }
    super.onDestroy()
  }
}
