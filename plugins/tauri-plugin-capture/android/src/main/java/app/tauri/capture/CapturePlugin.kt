package app.tauri.capture

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import androidx.activity.result.ActivityResult
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.tauri.Logger
import app.tauri.PermissionState
import app.tauri.annotation.ActivityCallback
import app.tauri.annotation.Command
import app.tauri.annotation.Permission
import app.tauri.annotation.PermissionCallback
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@TauriPlugin(
  permissions = [
    Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "recordAudio"),
    Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "postNotifications"),
    Permission(strings = [Manifest.permission.CAMERA], alias = "camera")
  ]
)
class CapturePlugin(private val activity: Activity) : Plugin(activity) {

  private fun recordingsDir(): File {
    return File(activity.filesDir, "recordings").apply { mkdirs() }
  }

  private fun newOutputFile(): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val short = UUID.randomUUID().toString().substring(0, 8)
    return File(recordingsDir(), "$stamp-$short.aac")
  }

  private fun audioGranted(): Boolean {
    return getPermissionState("recordAudio") == PermissionState.GRANTED
  }

  private fun notificationsGranted(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return ContextCompat.checkSelfPermission(
      activity,
      Manifest.permission.POST_NOTIFICATIONS
    ) == PackageManager.PERMISSION_GRANTED
  }

  @Command
  fun startRecording(invoke: Invoke) {
    try {
      val current = RecordingController.status()
      if (current.state == RecordingController.STATE_RECORDING ||
        current.state == RecordingController.STATE_PAUSED
      ) {
        val ret = JSObject()
        ret.put("path", current.path)
        invoke.resolve(ret)
        return
      }
      val missing = mutableListOf<String>()
      if (!audioGranted()) missing.add("recordAudio")
      if (!notificationsGranted()) missing.add("postNotifications")
      if (missing.isNotEmpty()) {
        requestPermissionForAliases(missing.toTypedArray(), invoke, "onStartPermissionResult")
        return
      }
      doStartRecording(invoke)
    } catch (e: Exception) {
      Logger.error("startRecording failed: ${e.message}")
      invoke.reject("No se pudo iniciar la grabación")
    }
  }

  @PermissionCallback
  fun onStartPermissionResult(invoke: Invoke) {
    try {
      if (!audioGranted()) {
        invoke.reject("Permiso de micrófono denegado")
        return
      }
      doStartRecording(invoke)
    } catch (e: Exception) {
      Logger.error("onStartPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo iniciar la grabación")
    }
  }

  private fun doStartRecording(invoke: Invoke) {
    val current = RecordingController.status()
    if (current.state == RecordingController.STATE_RECORDING ||
      current.state == RecordingController.STATE_PAUSED
    ) {
      val ret = JSObject()
      ret.put("path", current.path)
      invoke.resolve(ret)
      return
    }
    RecordingController.resetError()
    val file = newOutputFile()
    val intent = Intent(activity, RecordingService::class.java)
      .setAction(RecordingService.ACTION_START)
      .putExtra(RecordingService.EXTRA_OUTPUT_PATH, file.absolutePath)
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        activity.startForegroundService(intent)
      } else {
        activity.startService(intent)
      }
    } catch (e: Exception) {
      Logger.error("startForegroundService failed: ${e.message}")
      invoke.reject("No se pudo iniciar la grabación")
      return
    }
    // Resolve optimistically: the service reports STATE_RECORDING or
    // STATE_ERROR through getStatus, which the UI polls. Never block this
    // thread waiting: on some devices it is the main thread, and sleeping
    // here delays onStartCommand past the foreground-service timeout (the
    // system kills the app) or past any deadline (an orphan recorder keeps
    // running behind a rejection).
    val ret = JSObject()
    ret.put("path", file.absolutePath)
    invoke.resolve(ret)
  }

  @Command
  fun pauseRecording(invoke: Invoke) {
    val failure = RecordingController.pause()
    if (failure != null) invoke.reject(failure) else invoke.resolve()
  }

  @Command
  fun resumeRecording(invoke: Invoke) {
    val failure = RecordingController.resume()
    if (failure != null) invoke.reject(failure) else invoke.resolve()
  }

  @Command
  fun stopRecording(invoke: Invoke) {
    val outcome = RecordingController.stop(activity, null)
    val finished = outcome.finished
    if (finished == null) {
      invoke.reject(outcome.error ?: "No hay grabación activa")
      return
    }
    // A throwing MediaRecorder.stop() is a stop error for the UI, even
    // when valid frames were kept (R3-stop-failure-as-success): the file
    // stays on disk and keeps appearing in the recordings list.
    if (outcome.error != null) {
      invoke.reject(outcome.error)
      return
    }
    val ret = JSObject()
    ret.put("path", finished.path)
    ret.put("elapsedMs", finished.elapsedMs)
    ret.put("sizeBytes", finished.sizeBytes)
    invoke.resolve(ret)
  }

  @Command
  fun getStatus(invoke: Invoke) {
    ensureStartupRecovery()
    val snap = RecordingController.status()
    val ret = JSObject()
    ret.put("state", snap.state)
    if (snap.path != null) ret.put("path", snap.path)
    ret.put("elapsedMs", snap.elapsedMs)
    ret.put("sizeBytes", snap.sizeBytes)
    if (snap.resumeOriginalPath != null) ret.put("resumeOriginalPath", snap.resumeOriginalPath)
    if (snap.state == RecordingController.STATE_ERROR && snap.error != null) {
      ret.put("error", snap.error)
    }
    invoke.resolve(ret)
  }

  @Command
  fun listRecordings(invoke: Invoke) {
    ensureStartupRecovery()
    val files = try {
      recordingsDir().listFiles { file ->
        file.isFile && file.name.endsWith(".aac") && !file.name.endsWith(".segment.aac")
      }
        ?.sortedByDescending { it.lastModified() }
        .orEmpty()
    } catch (e: Exception) {
      Logger.error("listRecordings failed: ${e.message}")
      invoke.reject("No se pudo listar las grabaciones")
      return
    }
    val array = JSArray()
    for (file in files) {
      val entry = JSObject()
      entry.put("name", file.name)
      entry.put("sizeBytes", file.length())
      entry.put("modifiedMs", file.lastModified())
      val session = SessionStore.read(file.absolutePath)
      if (session != null && session.state == SessionStore.STATE_INTERRUPTED) {
        entry.put("status", "interrupted")
        entry.put("durationMs", session.durationMs)
        entry.put("discardedBytes", session.discardedBytes)
      } else {
        entry.put("status", "finished")
        entry.put("durationMs", session?.durationMs ?: 0L)
        entry.put("discardedBytes", 0L)
      }
      array.put(entry)
    }
    val ret = JSObject()
    ret.put("recordings", array)
    invoke.resolve(ret)
  }

  @Command
  fun recoveryReport(invoke: Invoke) {
    ensureStartupRecovery()
    val array = JSArray()
    for (sidecar in SessionStore.listSidecars(recordingsDir())) {
      val session = SessionStore.readSidecarFile(sidecar) ?: continue
      if (session.state != SessionStore.STATE_INTERRUPTED) continue
      val entry = JSObject()
      entry.put("path", session.path)
      entry.put("frames", session.frames)
      entry.put("durationMs", session.durationMs)
      entry.put("discardedBytes", session.discardedBytes)
      entry.put("maxLossMs", AdtsRecovery.maxLossMs(AdtsRecovery.DEFAULT_SAMPLE_RATE))
      array.put(entry)
    }
    val ret = JSObject()
    ret.put("reports", array)
    invoke.resolve(ret)
  }

  @Command
  fun resumeInterrupted(invoke: Invoke) {
    try {
      ensureStartupRecovery()
      val arg = invoke.getArgs().getString("path", null)
      if (arg.isNullOrEmpty()) {
        invoke.reject("Falta la ruta de la grabación")
        return
      }
      val live = RecordingController.status()
      if (live.state == RecordingController.STATE_RECORDING ||
        live.state == RecordingController.STATE_PAUSED
      ) {
        invoke.reject("Ya hay una grabación activa")
        return
      }
      val original = resolveInRecordings(arg)
      if (original == null || !original.exists()) {
        invoke.reject("No se encontró la grabación")
        return
      }
      // Re-scan at the join: the file on disk wins over any sidecar.
      val session = recoverOne(original.absolutePath)
      if (session == null) {
        invoke.reject("No se puede continuar esa grabación")
        return
      }
      val segment = File(recordingsDir(), original.nameWithoutExtension + ".segment.aac")
      try {
        if (segment.exists()) segment.delete()
      } catch (_: Exception) {
      }
      RecordingController.resetError()
      SessionStore.write(session.copy(resumeSegment = segment.absolutePath))
      val intent = Intent(activity, RecordingService::class.java)
        .setAction(RecordingService.ACTION_START)
        .putExtra(RecordingService.EXTRA_OUTPUT_PATH, segment.absolutePath)
        .putExtra(RecordingService.EXTRA_RESUME_ORIGINAL, original.absolutePath)
        .putExtra(RecordingService.EXTRA_RESUME_JOIN_MS, session.durationMs)
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          activity.startForegroundService(intent)
        } else {
          activity.startService(intent)
        }
      } catch (e: Exception) {
        Logger.error("resumeInterrupted failed: ${e.message}")
        SessionStore.write(session.copy(resumeSegment = null))
        invoke.reject("No se pudo continuar la grabación")
        return
      }
      val ret = JSObject()
      ret.put("path", original.absolutePath)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("resumeInterrupted failed: ${e.message}")
      invoke.reject("No se pudo continuar la grabación")
    }
  }

  // ------------------------------------------------------------------
  // Phase 0 camera comparison (S8d): CameraX, system camera, ML Kit.
  // Photos live in `filesDir/photos/`. No location is ever written.
  // ------------------------------------------------------------------

  private fun cameraGranted(): Boolean {
    return getPermissionState("camera") == PermissionState.GRANTED
  }

  private var pendingCameraxFile: String? = null
  private var pendingSystemCameraFile: String? = null

  @Command
  fun captureCamerax(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onCameraxPermissionResult")
        return
      }
      doCaptureCamerax(invoke)
    } catch (e: Exception) {
      Logger.error("captureCamerax failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @PermissionCallback
  fun onCameraxPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCaptureCamerax(invoke)
    } catch (e: Exception) {
      Logger.error("onCameraxPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  private fun doCaptureCamerax(invoke: Invoke) {
    val file = CameraCapture.newPhotoFile(activity, "camerax")
    pendingCameraxFile = file.absolutePath
    val intent = Intent(activity, CameraXCaptureActivity::class.java)
      .putExtra(CameraXCaptureActivity.EXTRA_OUTPUT_PATH, file.absolutePath)
    startActivityForResult(invoke, intent, "onCameraxResult")
  }

  @ActivityCallback
  fun onCameraxResult(invoke: Invoke, result: ActivityResult) {
    val path = pendingCameraxFile
    pendingCameraxFile = null
    try {
      if (result.resultCode != Activity.RESULT_OK || path == null) {
        if (path != null) try { File(path).delete() } catch (_: Exception) {}
        val err = result.data?.getStringExtra(CameraXCaptureActivity.EXTRA_ERROR)
        invoke.reject(err ?: "Captura cancelada")
        return
      }
      val file = File(path)
      if (!file.exists() || file.length() == 0L) {
        try { file.delete() } catch (_: Exception) {}
        invoke.reject("No se pudo tomar la foto")
        return
      }
      val ret = JSObject()
      ret.put("path", file.absolutePath)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("onCameraxResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @Command
  fun captureSystemCamera(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onSystemCameraPermissionResult")
        return
      }
      doCaptureSystemCamera(invoke)
    } catch (e: Exception) {
      Logger.error("captureSystemCamera failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @PermissionCallback
  fun onSystemCameraPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCaptureSystemCamera(invoke)
    } catch (e: Exception) {
      Logger.error("onSystemCameraPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  private fun doCaptureSystemCamera(invoke: Invoke) {
    val file = CameraCapture.newPhotoFile(activity, "system")
    val uri = try {
      FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
    } catch (e: Exception) {
      Logger.error("FileProvider failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
      return
    }
    val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
      putExtra(MediaStore.EXTRA_OUTPUT, uri)
      addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
      val resolve = intent.resolveActivity(activity.packageManager)
      if (resolve == null) {
        invoke.reject("No hay cámara del sistema disponible")
        return
      }
    } catch (e: Exception) {
      Logger.error("resolveActivity failed: ${e.message}")
      invoke.reject("No hay cámara del sistema disponible")
      return
    }
    pendingSystemCameraFile = file.absolutePath
    startActivityForResult(invoke, intent, "onSystemCameraResult")
  }

  @ActivityCallback
  fun onSystemCameraResult(invoke: Invoke, result: ActivityResult) {
    val path = pendingSystemCameraFile
    pendingSystemCameraFile = null
    try {
      if (result.resultCode != Activity.RESULT_OK || path == null) {
        if (path != null) try { File(path).delete() } catch (_: Exception) {}
        invoke.reject("Captura cancelada")
        return
      }
      val file = File(path)
      if (!file.exists() || file.length() == 0L) {
        try { file.delete() } catch (_: Exception) {}
        invoke.reject("La cámara del sistema no guardó la foto")
        return
      }
      val ret = JSObject()
      ret.put("path", file.absolutePath)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("onSystemCameraResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @Command
  fun captureMlkitScanner(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onMlkitPermissionResult")
        return
      }
      doCaptureMlkitScanner(invoke)
    } catch (e: Exception) {
      Logger.error("captureMlkitScanner failed: ${e.message}")
      invoke.reject("Escáner no disponible en este dispositivo")
    }
  }

  @PermissionCallback
  fun onMlkitPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCaptureMlkitScanner(invoke)
    } catch (e: Exception) {
      Logger.error("onMlkitPermissionResult failed: ${e.message}")
      invoke.reject("Escáner no disponible en este dispositivo")
    }
  }

  private fun doCaptureMlkitScanner(invoke: Invoke) {
    try {
      val options = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
        .setGalleryImportAllowed(false)
        .setPageLimit(1)
        .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
        .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL)
        .build()
      val scanner = com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(options)
      scanner.getStartScanIntent(activity)
        .addOnSuccessListener { intentSender ->
          try {
            val request = androidx.activity.result.IntentSenderRequest.Builder(intentSender).build()
            startIntentSenderForResult(invoke, request, "onMlkitScannerResult")
          } catch (e: Exception) {
            Logger.error("ML Kit launch failed: ${e.message}")
            invoke.reject("Escáner no disponible en este dispositivo")
          }
        }
        .addOnFailureListener { e ->
          Logger.error("ML Kit unavailable: ${e.message}")
          invoke.reject("Escáner no disponible en este dispositivo: ${e.message ?: "sin Google Play services"}")
        }
    } catch (e: Exception) {
      Logger.error("ML Kit start failed: ${e.message}")
      invoke.reject("Escáner no disponible en este dispositivo")
    }
  }

  @ActivityCallback
  fun onMlkitScannerResult(invoke: Invoke, result: ActivityResult) {
    try {
      if (result.resultCode != Activity.RESULT_OK || result.data == null) {
        invoke.reject("Captura cancelada")
        return
      }
      val scan = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(result.data!!)
      val pages = scan?.pages
      if (pages.isNullOrEmpty()) {
        invoke.reject("El escáner no devolvió páginas")
        return
      }
      val imageUri = pages[0].imageUri
      val dest = CameraCapture.newPhotoFile(activity, "mlkit")
      try {
        activity.contentResolver.openInputStream(imageUri)?.use { input ->
          dest.outputStream().use { output -> input.copyTo(output) }
        } ?: run {
          invoke.reject("No se pudo leer el escaneo")
          return
        }
      } catch (e: Exception) {
        Logger.error("ML Kit copy failed: ${e.message}")
        invoke.reject("No se pudo guardar el escaneo")
        return
      }
      if (!dest.exists() || dest.length() == 0L) {
        try { dest.delete() } catch (_: Exception) {}
        invoke.reject("No se pudo guardar el escaneo")
        return
      }
      val ret = JSObject()
      ret.put("path", dest.absolutePath)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("onMlkitScannerResult failed: ${e.message}")
      invoke.reject("Escáner no disponible en este dispositivo")
    }
  }

  private fun photoEntry(file: File): JSObject {
    val sniffed = CameraCapture.sniffFormat(file)
    val dims = CameraCapture.photoDimensions(file)
    val entry = JSObject()
    entry.put("name", file.name)
    entry.put("path", file.absolutePath)
    entry.put("method", CameraCapture.methodForName(file.name))
    entry.put("sizeBytes", file.length())
    entry.put("format", sniffed.format)
    entry.put("mime", sniffed.mime)
    entry.put("width", dims.width)
    entry.put("height", dims.height)
    entry.put("megapixels", CameraCapture.megapixels(dims.width, dims.height))
    entry.put("hasGps", CameraCapture.hasGps(file))
    entry.put("modifiedMs", file.lastModified())
    return entry
  }

  @Command
  fun inspectPhoto(invoke: Invoke) {
    try {
      val arg = invoke.getArgs().getString("path", null)
      if (arg.isNullOrEmpty()) {
        invoke.reject("Falta la ruta de la foto")
        return
      }
      val file = CameraCapture.resolveInPhotos(activity, arg)
      if (file == null || !file.exists() || !file.isFile) {
        invoke.reject("No se encontró la foto")
        return
      }
      val sniffed = CameraCapture.sniffFormat(file)
      val dims = CameraCapture.photoDimensions(file)
      val ret = JSObject()
      ret.put("path", file.absolutePath)
      ret.put("sizeBytes", file.length())
      ret.put("format", sniffed.format)
      ret.put("mime", sniffed.mime)
      ret.put("width", dims.width)
      ret.put("height", dims.height)
      ret.put("megapixels", CameraCapture.megapixels(dims.width, dims.height))
      ret.put("hasGps", CameraCapture.hasGps(file))
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("inspectPhoto failed: ${e.message}")
      invoke.reject("No se pudo inspeccionar la foto")
    }
  }

  @Command
  fun listPhotos(invoke: Invoke) {
    try {
      val files = try {
        CameraCapture.photosDir(activity).listFiles { file ->
          file.isFile && (file.name.endsWith(".jpg", ignoreCase = true) ||
            file.name.endsWith(".jpeg", ignoreCase = true) ||
            file.name.endsWith(".heic", ignoreCase = true))
        }?.sortedByDescending { it.lastModified() }.orEmpty()
      } catch (e: Exception) {
        Logger.error("listPhotos failed: ${e.message}")
        invoke.reject("No se pudieron listar las fotos")
        return
      }
      val array = JSArray()
      for (file in files) array.put(photoEntry(file))
      val ret = JSObject()
      ret.put("photos", array)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("listPhotos failed: ${e.message}")
      invoke.reject("No se pudieron listar las fotos")
    }
  }

  @Command
  fun deletePhoto(invoke: Invoke) {
    try {
      val arg = invoke.getArgs().getString("path", null)
      if (arg.isNullOrEmpty()) {
        invoke.reject("Falta la ruta de la foto")
        return
      }
      val file = CameraCapture.resolveInPhotos(activity, arg)
      if (file == null || !file.exists()) {
        invoke.reject("No se encontró la foto")
        return
      }
      try {
        if (!file.delete()) {
          invoke.reject("No se pudo borrar la foto")
          return
        }
      } catch (e: Exception) {
        Logger.error("deletePhoto failed: ${e.message}")
        invoke.reject("No se pudo borrar la foto")
        return
      }
      invoke.resolve()
    } catch (e: Exception) {
      Logger.error("deletePhoto failed: ${e.message}")
      invoke.reject("No se pudo borrar la foto")
    }
  }

  // ------------------------------------------------------------------
  // Phase-0 Zip64 measurement tool (S8e/S8f). Generates a > 4 GiB STORED
  // zip with sha256 per file, shares it and saves it through SAF. The
  // heavy work runs on a background thread; the Invoke resolves when
  // done. No foreground service: the work only runs while the UI stays
  // open. The temp zip is kept when the share sheet returns.
  // ------------------------------------------------------------------

  @Command
  fun makeTestPayload(invoke: Invoke) {
    val args = invoke.getArgs()
    val totalMb: Long? = if (args.isNull("totalMb")) null else args.optLong("totalMb", ZipTest.DEFAULT_TOTAL_MB)
    Thread {
      try {
        val report = ZipTest.makePayload(activity, totalMb)
        val ret = JSObject()
        ret.put("filesCount", report.filesCount)
        ret.put("totalBytes", report.totalBytes)
        ret.put("elapsedMs", report.elapsedMs)
        ret.put("freeBeforeBytes", report.freeBefore)
        ret.put("freeAfterBytes", report.freeAfter)
        invoke.resolve(ret)
      } catch (e: ZipTestFailure) {
        invoke.reject(e.message ?: "No se pudo generar los datos de prueba")
      } catch (e: Exception) {
        Logger.error("makeTestPayload failed: ${e.message}")
        invoke.reject("No se pudo generar los datos de prueba")
      }
    }.apply { isDaemon = true; start() }
  }

  @Command
  fun buildTestZip(invoke: Invoke) {
    Thread {
      try {
        val report = ZipTest.buildZip(activity)
        val ret = JSObject()
        ret.put("entries", report.entries)
        ret.put("zipBytes", report.zipBytes)
        ret.put("elapsedMs", report.elapsedMs)
        ret.put("peakHeapBytes", report.peakHeapBytes)
        ret.put("freeBeforeBytes", report.freeBefore)
        ret.put("freeAfterBytes", report.freeAfter)
        ret.put("path", report.path)
        invoke.resolve(ret)
      } catch (e: ZipTestFailure) {
        invoke.reject(e.message ?: "No se pudo armar el zip")
      } catch (e: Exception) {
        Logger.error("buildTestZip failed: ${e.message}")
        invoke.reject("No se pudo armar el zip")
      }
    }.apply { isDaemon = true; start() }
  }

  @Command
  fun shareTestZip(invoke: Invoke) {
    try {
      val zip = ZipTest.zipFile(activity)
      if (!zip.exists() || zip.length() == 0L) {
        invoke.reject("Primero armá el zip con «Armar zip»")
        return
      }
      val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", zip)
      val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      activity.startActivity(Intent.createChooser(send, "Compartir zip de prueba"))
      invoke.resolve()
    } catch (e: Exception) {
      Logger.error("shareTestZip failed: ${e.message}")
      invoke.reject("No se pudo compartir el zip")
    }
  }

  @Command
  fun saveTestZip(invoke: Invoke) {
    try {
      val zip = ZipTest.zipFile(activity)
      if (!zip.exists() || zip.length() == 0L) {
        invoke.reject("Primero armá el zip con «Armar zip»")
        return
      }
      val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "application/zip"
        putExtra(Intent.EXTRA_TITLE, ZipTest.ZIP_NAME)
      }
      // No resolveActivity() pre-check: on Android 11+ package visibility hides
      // the system document picker without a <queries> entry, so the check
      // reported «no picker» on a phone that has one. Launch and catch instead.
      try {
        startActivityForResult(invoke, intent, "onSaveZipResult")
      } catch (e: android.content.ActivityNotFoundException) {
        Logger.error("saveTestZip: no document picker: ${e.message}")
        invoke.reject("No hay selector de archivos disponible")
      }
    } catch (e: Exception) {
      Logger.error("saveTestZip failed: ${e.message}")
      invoke.reject("No se pudo guardar el zip")
    }
  }

  @ActivityCallback
  fun onSaveZipResult(invoke: Invoke, result: ActivityResult) {
    val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
    if (uri == null) {
      invoke.reject("Guardado cancelado")
      return
    }
    Thread {
      try {
        val report = ZipTest.copyZipToUri(activity, uri)
        val ret = JSObject()
        ret.put("bytesWritten", report.bytesWritten)
        ret.put("elapsedMs", report.elapsedMs)
        invoke.resolve(ret)
      } catch (e: ZipTestFailure) {
        invoke.reject(e.message ?: "No se pudo guardar el zip")
      } catch (e: Exception) {
        Logger.error("onSaveZipResult failed: ${e.message}")
        invoke.reject("No se pudo guardar el zip")
      }
    }.apply { isDaemon = true; start() }
  }

  @Command
  fun deleteTestData(invoke: Invoke) {
    Thread {
      try {
        val report = ZipTest.deleteTestData(activity)
        val ret = JSObject()
        ret.put("deletedFiles", report.deletedFiles)
        ret.put("freedBytes", report.freedBytes)
        invoke.resolve(ret)
      } catch (e: ZipTestFailure) {
        invoke.reject(e.message ?: "No se pudo borrar los datos de prueba")
      } catch (e: Exception) {
        Logger.error("deleteTestData failed: ${e.message}")
        invoke.reject("No se pudo borrar los datos de prueba")
      }
    }.apply { isDaemon = true; start() }
  }

  /** Only files inside the recordings dir, never segments or sidecars. */
  private fun resolveInRecordings(arg: String): File? {
    return try {
      val base = recordingsDir().canonicalPath
      val candidate = if (File(arg).isAbsolute) File(arg) else File(recordingsDir(), arg)
      val canonical = candidate.canonicalPath
      if (!canonical.startsWith(base + File.separator)) return null
      if (!canonical.endsWith(".aac") || canonical.endsWith(".segment.aac")) return null
      File(canonical)
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Recovery on app start (also runs on the first status/list call after a
   * launch): any sidecar that is not finished while no service is recording
   * means the recording was interrupted. The file is truncated at the last
   * complete valid frame and the session is marked interrupted with the
   * recovered duration and the discarded bytes. Runs once per process; a
   * live recording is never touched.
   */
  private var recoveryDone = false

  @Synchronized
  private fun ensureStartupRecovery() {
    if (recoveryDone) return
    recoveryDone = true
    try {
      val live = RecordingController.status()
      val livePath = if (live.state == RecordingController.STATE_RECORDING ||
        live.state == RecordingController.STATE_PAUSED
      ) {
        live.path
      } else {
        null
      }
      for (sidecar in SessionStore.listSidecars(recordingsDir())) {
        val session = SessionStore.readSidecarFile(sidecar) ?: continue
        if (session.state == SessionStore.STATE_FINISHED) continue
        if (livePath != null &&
          (session.path == livePath || session.resumeSegment == livePath)
        ) {
          continue
        }
        recoverOne(session.path)
      }
    } catch (e: Exception) {
      Logger.error("Startup recovery failed: ${e.message}")
    }
  }

  /**
   * Truncates [outputPath] at the last complete valid frame and marks its
   * session interrupted. Returns the updated session, or null when nothing
   * recoverable is left (the file and sidecar are deleted).
   */
  private fun recoverOne(outputPath: String): RecordingSession? {
    val file = File(outputPath)
    if (!file.exists()) {
      SessionStore.delete(outputPath)
      return null
    }
    val previous = SessionStore.read(outputPath)
    previous?.resumeSegment?.let { leftover ->
      try {
        File(leftover).delete()
      } catch (_: Exception) {
      }
      SessionStore.delete(leftover)
    }
    val scan = AdtsRecovery.truncateFile(file)
    if (scan.frames == 0) {
      try {
        file.delete()
      } catch (_: Exception) {
      }
      SessionStore.delete(outputPath)
      return null
    }
    val updated = RecordingSession(
      path = outputPath,
      startedAt = previous?.startedAt ?: System.currentTimeMillis(),
      state = SessionStore.STATE_INTERRUPTED,
      elapsedMs = scan.durationMs,
      durationMs = scan.durationMs,
      discardedBytes = scan.discardedBytes,
      frames = scan.frames,
      markers = previous?.markers.orEmpty(),
      resumeSegment = null
    )
    SessionStore.write(updated)
    return updated
  }
}
