package app.tauri.capture

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import app.tauri.Logger
import app.tauri.PermissionState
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
    Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "postNotifications")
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
    val finished = RecordingController.stop(activity, null)
    if (finished == null) {
      invoke.reject("No hay grabación activa")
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
    val snap = RecordingController.status()
    val ret = JSObject()
    ret.put("state", snap.state)
    if (snap.path != null) ret.put("path", snap.path)
    ret.put("elapsedMs", snap.elapsedMs)
    ret.put("sizeBytes", snap.sizeBytes)
    if (snap.state == RecordingController.STATE_ERROR && snap.error != null) {
      ret.put("error", snap.error)
    }
    invoke.resolve(ret)
  }

  @Command
  fun listRecordings(invoke: Invoke) {
    val files = try {
      recordingsDir().listFiles { file -> file.isFile && file.name.endsWith(".aac") }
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
      array.put(entry)
    }
    val ret = JSObject()
    ret.put("recordings", array)
    invoke.resolve(ret)
  }
}
