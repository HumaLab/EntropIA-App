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
