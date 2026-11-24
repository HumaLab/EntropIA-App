package app.tauri.capture

import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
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

/**
 * Minimal in-app CameraX capture for the phase-0 measurement (S8d).
 *
 * Shows a preview with a shutter button, takes one still with the back
 * camera at maximum resolution and writes it as JPEG to the path given in
 * [EXTRA_OUTPUT_PATH]. No location metadata is ever attached.
 */
class CameraXCaptureActivity : AppCompatActivity() {
  companion object {
    const val EXTRA_OUTPUT_PATH = "output_path"
    const val EXTRA_ERROR = "error"
  }

  private var imageCapture: ImageCapture? = null

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val outputPath = intent.getStringExtra(EXTRA_OUTPUT_PATH)
    if (outputPath.isNullOrEmpty()) {
      intent.putExtra(EXTRA_ERROR, "Falta la ruta de salida")
      setResult(RESULT_CANCELED, intent)
      finish()
      return
    }

    val root = FrameLayout(this)
    val previewView = PreviewView(this).apply {
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT
      )
    }
    val shutter = Button(this).apply {
      text = "Capturar"
      val params = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        FrameLayout.LayoutParams.WRAP_CONTENT
      )
      params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
      params.bottomMargin = 64
      layoutParams = params
    }
    root.addView(previewView)
    root.addView(shutter)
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
        intent.putExtra(EXTRA_ERROR, "No se pudo iniciar la cámara")
        setResult(RESULT_CANCELED, intent)
        finish()
      }
    }, ContextCompat.getMainExecutor(this))

    shutter.setOnClickListener {
      shutter.isEnabled = false
      val capture = imageCapture
      if (capture == null) {
        intent.putExtra(EXTRA_ERROR, "Cámara no lista")
        setResult(RESULT_CANCELED, intent)
        finish()
        return@setOnClickListener
      }
      val output = ImageCapture.OutputFileOptions.Builder(File(outputPath)).build()
      capture.takePicture(
        output,
        ContextCompat.getMainExecutor(this),
        object : ImageCapture.OnImageSavedCallback {
          override fun onImageSaved(results: ImageCapture.OutputFileResults) {
            setResult(RESULT_OK, intent)
            finish()
          }

          override fun onError(exception: ImageCaptureException) {
            Logger.error("CameraX capture failed: ${exception.message}")
            intent.putExtra(EXTRA_ERROR, "No se pudo tomar la foto")
            setResult(RESULT_CANCELED, intent)
            finish()
          }
        }
      )
    }
  }
}
