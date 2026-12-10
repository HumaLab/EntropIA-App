package app.tauri.capture

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import androidx.activity.result.ActivityResult
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import app.tauri.Logger
import app.tauri.capture.ml.DocOrientationClassifier
import app.tauri.capture.ml.DocQuadDetector
import app.tauri.capture.ml.ModelCatalog
import app.tauri.capture.ml.ModelJobs
import app.tauri.capture.ml.ModelStore
import app.tauri.capture.ml.NeuralSettings
import app.tauri.capture.ml.OcrEngine
import app.tauri.capture.ml.OnnxEngine
import app.tauri.capture.ml.PageDewarpA7
import app.tauri.capture.ml.UvDocDewarper
import app.tauri.capture.ml.UvDocGate
import app.tauri.capture.transcribe.TranscriptionController
import app.tauri.capture.transcribe.TranscriptionErrors
import app.tauri.capture.transcribe.TranscriptionResult
import app.tauri.capture.transcribe.TranscriptionService
import app.tauri.capture.transcribe.isValidTranscriptionItemId
import app.tauri.capture.transcribe.resolveTranscribableAudio
import app.tauri.capture.transcribe.transcriptionModelIds
import app.tauri.PermissionState
import app.tauri.annotation.ActivityCallback
import kotlin.math.roundToInt
import kotlin.math.sqrt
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
    Permission(strings = [Manifest.permission.CAMERA], alias = "camera"),
    Permission(
      strings = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION],
      alias = "location"
    ),
    Permission(strings = [Manifest.permission.BLUETOOTH_CONNECT], alias = "bluetoothConnect")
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
      // T32 S6 (JD-A-004): never hand a live or pending recording's path
      // to a new caller (it may be another interview); refuse instead.
      // T15 S5c: single joint read (state + BT wait + finalizing stop)
      // so a start during the close is refused here too, not only at the
      // reservation in doStartRecording.
      val refusal = RecordingStartGuard.refuseStart(RecordingController.startSnapshot())
      if (refusal != null) {
        invoke.reject(refusal)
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

  private fun readInputDeviceId(invoke: Invoke): String? {
    return try {
      invoke.getArgs().getString("inputDeviceId", null)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * T7 S5c BLUETOOTH_CONNECT is needed on API 31+ only for the BT route
   * (`setCommunicationDevice`; listing via `getDevices` works without it,
   * so the selector shows BT entries before any permission prompt). Only
   * a Bluetooth pick requests it, and a denial still starts on the
   * built-in mic with `inputFallback` (never a hard rejection).
   */
  private fun bluetoothConnectGranted(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
    return try {
      ContextCompat.checkSelfPermission(
        activity,
        Manifest.permission.BLUETOOTH_CONNECT
      ) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
      true
    }
  }

  private fun isBluetoothPick(inputDeviceId: String?): Boolean {
    if (inputDeviceId.isNullOrBlank()) return false
    return try {
      val audio = activity.getSystemService(Activity.AUDIO_SERVICE) as? android.media.AudioManager
        ?: return false
      val infos = try {
        audio.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)
      } catch (_: Exception) {
        return false
      }
      val mapped = InputDevices.map(
        infos.map { info ->
          InputDevices.RawInput(info.id, info.type, info.productName?.toString())
        }
      )
      InputDevices.findById(mapped, inputDeviceId)?.type == InputDevices.TYPE_BLUETOOTH
    } catch (_: Exception) {
      false
    }
  }

  /** S5a instant refusal before the service even launches. */
  private fun rejectWhenNoRoom(invoke: Invoke, message: String): Boolean {
    if (StorageGuard.canStart(StorageStat.freeBytes(activity.filesDir))) return false
    invoke.reject(message)
    return true
  }

  /** T6 S5b L1 app language for the notification (`es`/`en`, else device). */
  private fun readAppLang(invoke: Invoke): String? {
    return try {
      invoke.getArgs().getString("lang", null)?.takeIf { it == "es" || it == "en" }
    } catch (_: Exception) {
      null
    }
  }

  @PermissionCallback
  fun onBluetoothPermissionResult(invoke: Invoke) {
    // B1: the ask already happened (granted or denied, even "don't ask
    // again"), so never re-ask: denial still starts on the built-in mic
    // with inputFallback; the status (not a rejection) explains it.
    try {
      doStartRecording(invoke, permissionAsked = true)
    } catch (e: Exception) {
      Logger.error("onBluetoothPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo iniciar la grabación")
    }
  }

  private fun doStartRecording(invoke: Invoke, permissionAsked: Boolean = false) {
    RecordingController.appLang = readAppLang(invoke)
    val pendingInput = readInputDeviceId(invoke)
    // B1: ask BLUETOOTH_CONNECT at most once per start; the pure helper
    // pins the don't-loop decision (JVM-tested).
    if (InputDevices.shouldAskBluetoothPermission(
        isBluetoothPick(pendingInput),
        bluetoothConnectGranted(),
        permissionAsked
      )
    ) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        requestPermissionForAliases(arrayOf("bluetoothConnect"), invoke, "onBluetoothPermissionResult")
        return
      }
    }
    // T16 S5c: the reserve/intent/release protocol lives in StartGate
    // (JUnit-pinned); the body returns true only after the intent was sent.
    var resolvedPath: String? = null
    StartGate.run(
      RecordingController.startReservation,
      RecordingController::startSnapshot,
      { invoke.reject(it) }
    ) {
      RecordingController.resetError()
      if (rejectWhenNoRoom(invoke, "No hay espacio suficiente para grabar")) return@run false
      val file = newOutputFile()
      val intent = Intent(activity, RecordingService::class.java)
        .setAction(RecordingService.ACTION_START)
        .putExtra(RecordingService.EXTRA_OUTPUT_PATH, file.absolutePath)
        .putExtra(RecordingService.EXTRA_INPUT_DEVICE_ID, pendingInput)
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          activity.startForegroundService(intent)
        } else {
          activity.startService(intent)
        }
      } catch (e: Exception) {
        Logger.error("startForegroundService failed: ${e.message}")
        invoke.reject("No se pudo iniciar la grabación")
        return@run false
      }
      // Resolve optimistically: the service reports STATE_RECORDING or
      // STATE_ERROR through getStatus, which the UI polls. Never block this
      // thread waiting: on some devices it is the main thread, and sleeping
      // here delays onStartCommand past the foreground-service timeout (the
      // system kills the app) or past any deadline (an orphan recorder keeps
      // running behind a rejection).
      resolvedPath = file.absolutePath
      true
    }
    // Resolve only after the gate returned: the intent is already queued and
    // the reservation stays held for the service, whatever resolve() does.
    resolvedPath?.let { invoke.resolve(JSObject().apply { put("path", it) }) }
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
    ret.put("durationMs", finished.durationMs)
    invoke.resolve(ret)
  }

  @Command
  fun getRecordingLevel(invoke: Invoke) {
    try {
      val ret = JSObject()
      ret.put("amplitude", RecordingController.maxAmplitude())
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("getRecordingLevel failed: ${e.message}")
      invoke.reject("No se pudo leer el nivel de audio")
    }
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
    // S5a: sticky stop reason plus the room/time left for the UI warning.
    // Unknown room is omitted (null) instead of a bogus number; the UI
    // treats missing room as no warning. Guards stay fail-open.
    if (snap.stopReason != null) ret.put("stopReason", snap.stopReason)
    // T6 S5b: sticky interruption pause (reason + audio-timeline ms +
    // whether the call is still active). The UI adds one marker at
    // interruptionAtMs through the store and shows the Resume banner.
    if (snap.pauseReason != null) ret.put("pauseReason", snap.pauseReason)
    if (snap.interruptionAtMs != null) ret.put("interruptionAtMs", snap.interruptionAtMs)
    if (snap.interruptionActive != null) ret.put("interruptionActive", snap.interruptionActive)
    // T6 S5b M1 session marks (segment-relative); the UI adds the join
    // offset and syncs any missing store markers from this list.
    if (snap.interruptionMarks.isNotEmpty()) {
      val marks = JSArray()
      for (mark in snap.interruptionMarks) marks.put(mark)
      ret.put("interruptionMarks", marks)
    }
    val free: Long? = if (snap.freeBytes >= 0L) {
      snap.freeBytes
    } else {
      StorageStat.freeBytesOrNull(activity.filesDir)
    }
    // T7 S5c currently used input; the UI explains fallback/switch.
    val inputObj = JSObject()
    inputObj.put("type", snap.inputDeviceType ?: InputDevices.TYPE_BUILTIN)
    inputObj.put("name", snap.inputDeviceName ?: InputDevices.TYPE_BUILTIN)
    ret.put("inputDevice", inputObj)
    if (snap.inputFallback) ret.put("inputFallback", true)
    if (snap.inputChanged) ret.put("inputChanged", true)
    if (free != null) {
      ret.put("freeBytes", free)
      ret.put("estimatedMinutesLeft", StorageGuard.minutesLeft(free))
    }
    invoke.resolve(ret)
  }

  /**
   * T7 S5c list of recordable inputs from
   * `AudioManager.getDevices(GET_DEVICES_INPUTS)`, built-in first.
   * Needs no runtime permission on any API: `setCommunicationDevice`
   * (API 31+) is the call that needs BLUETOOTH_CONNECT, requested only
   * when the user picks a Bluetooth device.
   */
  @Command
  fun listInputDevices(invoke: Invoke) {
    try {
      val audio = activity.getSystemService(Activity.AUDIO_SERVICE) as? android.media.AudioManager
      val infos = try {
        audio?.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS)?.toList().orEmpty()
      } catch (e: SecurityException) {
        Logger.error("listInputDevices needs permission: ${e.message}")
        invoke.reject("Permiso de Bluetooth denegado")
        return
      } catch (e: Exception) {
        Logger.error("listInputDevices failed: ${e.message}")
        invoke.reject("No se pudo listar los micrófonos")
        return
      }
      val mapped = InputDevices.map(
        infos.map { info ->
          InputDevices.RawInput(info.id, info.type, info.productName?.toString())
        }
      )
      val array = JSArray()
      for (device in mapped) {
        val entry = JSObject()
        entry.put("id", device.id)
        entry.put("type", device.type)
        entry.put("name", device.name)
        array.put(entry)
      }
      val ret = JSObject()
      ret.put("inputs", array)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("listInputDevices failed: ${e.message}")
      invoke.reject("No se pudo listar los micrófonos")
    }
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
        // T12 S5a: when the sidecar has no measured duration (missing
        // or unreadable sidecar), scan the file itself so an adopted
        // finished-but-unregistered recording registers the audio's own
        // duration instead of a fabricated 1 ms. A scan that still finds
        // no frames stays 0 (unknown): the UI does not adopt it.
        val sidecarDurationMs = session?.durationMs
        val scannedDurationMs = if ((sidecarDurationMs ?: 0L) > 0L) {
          0L
        } else {
          try {
            AdtsRecovery.scanFile(file).durationMs
          } catch (_: Exception) {
            0L
          }
        }
        entry.put(
          "durationMs",
          AdtsRecovery.resolveFinishedDurationMs(sidecarDurationMs, scannedDurationMs)
        )
        entry.put("discardedBytes", 0L)
        // S5a M1: lets init adopt a finished-but-unregistered file and
        // show the low-space message once.
        if (session != null && session.markers.any { it.label == StorageGuard.STOP_REASON_LOW_SPACE }) {
          entry.put("stopReason", StorageGuard.STOP_REASON_LOW_SPACE)
        }
      }
      // T6 S5b M1 joined-timeline marks; the UI syncs missing markers.
      val interruptions = session?.interruptions.orEmpty()
      if (interruptions.isNotEmpty()) {
        val marks = JSArray()
        for (mark in interruptions) marks.put(mark)
        entry.put("interruptionMarks", marks)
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
    doResumeInterrupted(invoke, permissionAsked = false)
  }

  private fun doResumeInterrupted(invoke: Invoke, permissionAsked: Boolean = false) {
    try {
      ensureStartupRecovery()
      val resumeInput = readInputDeviceId(invoke)
      // B1: same ask-once contract as start (JVM-tested helper).
      if (InputDevices.shouldAskBluetoothPermission(
          isBluetoothPick(resumeInput),
          bluetoothConnectGranted(),
          permissionAsked
        )
      ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
          requestPermissionForAliases(arrayOf("bluetoothConnect"), invoke, "onBluetoothPermissionResultResume")
          return
        }
      }
      val arg = invoke.getArgs().getString("path", null)
      if (arg.isNullOrEmpty()) {
        invoke.reject("Falta la ruta de la grabación")
        return
      }
      // T16 S5c: same StartGate as doStartRecording (JUnit-pinned): the
      // body returns true only after the intent was sent.
      var resolvedPath: String? = null
      StartGate.run(
        RecordingController.startReservation,
        RecordingController::startSnapshot,
        { invoke.reject(it) }
      ) {
        if (rejectWhenNoRoom(invoke, "No hay espacio suficiente para continuar la grabación")) return@run false
        val original = resolveInRecordings(arg)
        if (original == null || !original.exists()) {
          invoke.reject("No se encontró la grabación")
          return@run false
        }
        // Re-scan at the join: the file on disk wins over any sidecar.
        val session = recoverOne(original.absolutePath)
        if (session == null) {
          invoke.reject("No se puede continuar esa grabación")
          return@run false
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
          .putExtra(RecordingService.EXTRA_INPUT_DEVICE_ID, resumeInput)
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
          return@run false
        }
        resolvedPath = original.absolutePath
        true
      }
      resolvedPath?.let { invoke.resolve(JSObject().apply { put("path", it) }) }
    } catch (e: Exception) {
      Logger.error("resumeInterrupted failed: ${e.message}")
      invoke.reject("No se pudo continuar la grabación")
    }
  }

  @PermissionCallback
  fun onBluetoothPermissionResultResume(invoke: Invoke) {
    // B1: the ask already happened, so never re-ask. Same fallback
    // contract as start: denial still continues on the built-in mic,
    // reported via status.
    try {
      doResumeInterrupted(invoke, permissionAsked = true)
    } catch (e: Exception) {
      Logger.error("onBluetoothPermissionResultResume failed: ${e.message}")
      invoke.reject("No se pudo continuar la grabación")
    }
  }

  /** Camera permission gate for the document session and photo capture. */
  private fun cameraGranted(): Boolean {
    return getPermissionState("camera") == PermissionState.GRANTED
  }

  /** Precise location (FINE) granted: both FINE+COARSE map to alias `location`. */
  private fun preciseLocationGranted(): Boolean {
    if (getPermissionState("location") == PermissionState.GRANTED) return true
    return ContextCompat.checkSelfPermission(
      activity,
      Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED
  }

  private fun readGpsEnabled(invoke: Invoke): Boolean {
    val requested = try {
      invoke.getArgs().getBoolean("gpsEnabled", false)
    } catch (_: Exception) {
      false
    }
    return GpsLocation.effectiveGps(requested, nativeGpsEnabled(), fineLocationGranted())
  }

  /** Native GPS switch (R1-GPS-BACKEND-BYPASS): SharedPreferences, default off. */
  private fun nativeGpsEnabled(): Boolean {
    return try { activity.getSharedPreferences("entropia_capture", Context.MODE_PRIVATE).getBoolean("gps_enabled", false) } catch (_: Exception) { false }
  }

  private fun setNativeGpsEnabled(value: Boolean) {
    try { activity.getSharedPreferences("entropia_capture", Context.MODE_PRIVATE).edit().putBoolean("gps_enabled", value).apply() } catch (_: Exception) {}
  }

  private fun fineLocationGranted(): Boolean {
    return ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
  }

  /**
   * R6 S6 current fix for interview defaults: the freshest usable
   * last-known fix (GPS + NETWORK, never Play services). Null when the
   * native GPS switch is off, FINE is missing, or nothing qualifies —
   * GPS off never yields coordinates.
   */
  @Command
  fun currentLocation(invoke: Invoke) {
    try {
      val ret = JSObject()
      val fix = lastKnownUsableFix()
      if (fix != null) {
        ret.put("latitude", fix.latitude)
        ret.put("longitude", fix.longitude)
        // S6: horizontal accuracy (meters) when the fix records one;
        // absent otherwise (older reads treat it as status-only).
        val accuracy = fix.accuracyM
        if (accuracy != null && accuracy.isFinite() && accuracy >= 0f) {
          ret.put("accuracy", accuracy.toDouble())
        }
      }
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("currentLocation failed: ${e.message}")
      invoke.reject("No se pudo leer la ubicación")
    }
  }

  private fun lastKnownUsableFix(): GpsLocation.Fix? {
    try {
      if (!nativeGpsEnabled() || !fineLocationGranted()) return null
      val lm = activity.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        ?: return null
      val fixes = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).map { provider ->
        try {
          val last = lm.getLastKnownLocation(provider) ?: return@map null
          GpsLocation.Fix(
            latitude = last.latitude,
            longitude = last.longitude,
            altitude = if (last.hasAltitude()) last.altitude else null,
            timestampMs = last.time,
            provider = last.provider ?: GpsLocation.GPS_PROVIDER,
            accuracyM = if (last.hasAccuracy()) last.accuracy else null
          )
        } catch (_: SecurityException) {
          null
        }
      }
      return GpsLocation.chooseUsableFix(System.currentTimeMillis(), fixes)
    } catch (_: SecurityException) {
      return null
    } catch (_: Exception) {
      return null
    }
  }

  private fun resolveGpsConsent(invoke: Invoke, precise: Boolean) {
    setNativeGpsEnabled(precise)
    val ret = JSObject()
    ret.put("granted", true)
    ret.put("precise", precise)
    invoke.resolve(ret)
  }

  @Command
  fun requestLocationPermission(invoke: Invoke) {
    try {
      val enable = try { invoke.getArgs().optBoolean("enable", true) } catch (_: Exception) { true }
      if (!enable) {
        setNativeGpsEnabled(false)
        val ret = JSObject()
        ret.put("granted", preciseLocationGranted())
        ret.put("precise", false)
        invoke.resolve(ret)
        return
      }
      if (preciseLocationGranted()) {
        showGpsConfirmDialog(invoke)
        return
      }
      requestPermissionForAliases(arrayOf("location"), invoke, "onLocationPermissionResult")
    } catch (e: Exception) {
      Logger.error("requestLocationPermission failed: ${e.message}")
      invoke.reject("No se pudo pedir el permiso de ubicación")
    }
  }

  @PermissionCallback
  fun onLocationPermissionResult(invoke: Invoke) {
    try {
      if (!preciseLocationGranted()) {
        setNativeGpsEnabled(false)
        val any = ContextCompat.checkSelfPermission(
          activity,
          Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val ret = JSObject()
        ret.put("granted", any)
        ret.put("precise", false)
        invoke.resolve(ret)
        return
      }
      showGpsConfirmDialog(invoke)
    } catch (e: Exception) {
      Logger.error("onLocationPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo pedir el permiso de ubicación")
    }
  }

  private fun showGpsConfirmDialog(invoke: Invoke) {
    try {
      // I8 (a): the web layer passes the app language (`es`/`en`) as
      // `lang`; absent follows the device locale — the same contract
      // as the camera labels (see readCameraLang).
      val lang = readCameraLang(invoke)
      activity.runOnUiThread {
        try {
          AlertDialog.Builder(activity)
            .setMessage(BurstCapture.gpsConfirmMessage(lang))
            .setPositiveButton(BurstCapture.gpsConfirmAllow(lang)) { _, _ -> resolveGpsConsent(invoke, true) }
            .setNegativeButton(BurstCapture.gpsConfirmLater(lang)) { _, _ -> resolveGpsConsent(invoke, false) }
            .setOnCancelListener { resolveGpsConsent(invoke, false) }
            .show()
        } catch (e: Exception) {
          Logger.error("showGpsConfirmDialog failed: ${e.message}")
          invoke.reject("No se pudo pedir el permiso de ubicación")
        }
      }
    } catch (e: Exception) {
      Logger.error("showGpsConfirmDialog failed: ${e.message}")
      invoke.reject("No se pudo pedir el permiso de ubicación")
    }
  }

  // ------------------------------------------------------------------
  // T3 Documento / T4 Foto: multi-page session, single photo, thumbnails
  // and the native page editor. Captures are JPEG quality 90, back camera,
  // max sensor resolution capped at 100 MP, no location metadata. Edits
  // always produce a NEW file; originals are only read, never written.
  // ------------------------------------------------------------------

  @Command
  fun captureDocumentSession(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onDocumentSessionPermissionResult")
        return
      }
      doCaptureDocumentSession(invoke)
    } catch (e: Exception) {
      Logger.error("captureDocumentSession failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @PermissionCallback
  fun onDocumentSessionPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCaptureDocumentSession(invoke)
    } catch (e: Exception) {
      Logger.error("onDocumentSessionPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  /**
   * R11 S11 accessibility language for the camera controls (`es`/`en`).
   * The TS side passes the app language; absent follows the device locale
   * inside [BurstCapture].
   */
  private fun readCameraLang(invoke: Invoke): String? {
    return try {
      invoke.getArgs().getString("lang", null)?.takeIf { it == "es" || it == "en" }
    } catch (_: Exception) {
      null
    }
  }

  /**
   * I8 (c): destination batch for the camera top bar («va a {lote}»).
   * Trimmed, null when blank — the activity then shows only the mode
   * pill (see [BurstCapture.normalizeBatchName]).
   */
  private fun readBatchName(invoke: Invoke): String? {
    return try {
      BurstCapture.normalizeBatchName(invoke.getArgs().getString("batchName", null))
    } catch (_: Exception) {
      null
    }
  }

  private fun doCaptureDocumentSession(invoke: Invoke) {
    val dir = CameraCapture.photosDir(activity)
    val gpsEnabled = readGpsEnabled(invoke)
    val intent = Intent(activity, CameraXCaptureActivity::class.java)
      .putExtra(CameraXCaptureActivity.EXTRA_SESSION, true)
      .putExtra(CameraXCaptureActivity.EXTRA_OUTPUT_DIR, dir.absolutePath)
      .putExtra(CameraXCaptureActivity.EXTRA_GPS_ENABLED, gpsEnabled)
      .putExtra(CameraXCaptureActivity.EXTRA_FILE_PREFIX, BurstCapture.DOCUMENT_PREFIX)
      .putExtra(CameraXCaptureActivity.EXTRA_LANG, readCameraLang(invoke))
      .putExtra(CameraXCaptureActivity.EXTRA_BATCH_NAME, readBatchName(invoke))
    startActivityForResult(invoke, intent, "onDocumentSessionResult")
  }

  // ------------------------------------------------------------------
  // R11 S11 photo burst: the camera stays open, every shutter press
  // saves one photo (same post-processing as the single shot: JPEG,
  // GPS rule, EXIF orientation bake, per-shot location result), and
  // «Listo» returns every shot. The TS side creates ONE photo item per
  // shot. «Volver a sacar» stays single-shot (`capturePhoto`).
  // ------------------------------------------------------------------

  @Command
  fun capturePhotos(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onPhotoSessionPermissionResult")
        return
      }
      doCapturePhotoSession(invoke)
    } catch (e: Exception) {
      Logger.error("capturePhotos failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @PermissionCallback
  fun onPhotoSessionPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCapturePhotoSession(invoke)
    } catch (e: Exception) {
      Logger.error("onPhotoSessionPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  private fun doCapturePhotoSession(invoke: Invoke) {
    val dir = CameraCapture.photosDir(activity)
    val gpsEnabled = readGpsEnabled(invoke)
    val intent = Intent(activity, CameraXCaptureActivity::class.java)
      .putExtra(CameraXCaptureActivity.EXTRA_SESSION, true)
      .putExtra(CameraXCaptureActivity.EXTRA_OUTPUT_DIR, dir.absolutePath)
      .putExtra(CameraXCaptureActivity.EXTRA_GPS_ENABLED, gpsEnabled)
      .putExtra(CameraXCaptureActivity.EXTRA_FILE_PREFIX, BurstCapture.PHOTO_PREFIX)
      .putExtra(CameraXCaptureActivity.EXTRA_LANG, readCameraLang(invoke))
      .putExtra(CameraXCaptureActivity.EXTRA_BATCH_NAME, readBatchName(invoke))
    startActivityForResult(invoke, intent, "onPhotoSessionResult")
  }

  @ActivityCallback
  fun onPhotoSessionResult(invoke: Invoke, result: ActivityResult) {
    resolveSessionResult(invoke, result, emptyMessage = "No se capturó ninguna foto", tag = "onPhotoSessionResult")
  }

  /**
   * Shared session-result builder (T3 documents, R11 photo burst):
   * keeps only the files that survived, aligned with their own
   * per-shot reports through [BurstCapture.alignResults] (JVM-tested),
   * falling back to the EXIF when a stale activity omits the arrays.
   * The per-shot shutter times (`takenAt`, epoch ms or NULL) travel
   * only on the aligned branch, never on the EXIF fallback.
   */
  private fun resolveSessionResult(invoke: Invoke, result: ActivityResult, emptyMessage: String, tag: String) {
    try {
      if (result.resultCode != Activity.RESULT_OK) {
        val err = result.data?.getStringExtra(CameraXCaptureActivity.EXTRA_ERROR)
        invoke.reject(err ?: "Captura cancelada")
        return
      }
      val raw = result.data?.getStringArrayListExtra(CameraXCaptureActivity.EXTRA_OUTPUT_PATHS)
        .orEmpty()
      val kept = raw.map { path ->
        try {
          val file = File(path)
          file.isFile && file.length() > 0L
        } catch (_: Exception) {
          false
        }
      }
      if (kept.none { it }) {
        invoke.reject(emptyMessage)
        return
      }
      val reported = result.data?.getStringArrayListExtra(CameraXCaptureActivity.EXTRA_LOCATIONS)
        .orEmpty()
      val lats = result.data?.getDoubleArrayExtra(CameraXCaptureActivity.EXTRA_LATITUDES)
      val lons = result.data?.getDoubleArrayExtra(CameraXCaptureActivity.EXTRA_LONGITUDES)
      val locations = JSArray()
      val array = JSArray()
      val ret = JSObject()
      if (reported.size == raw.size && lats != null && lons != null &&
        lats.size == raw.size && lons.size == raw.size
      ) {
        val aligned = BurstCapture.alignResults(raw, reported, lats, lons, kept)
        for (path in aligned.paths) array.put(path)
        for (location in aligned.locations) locations.put(location)
        val latitudes = JSArray()
        val longitudes = JSArray()
        for (i in aligned.latitudes.indices) {
          val lat = aligned.latitudes[i]
          val lon = aligned.longitudes[i]
          if (lat != null) latitudes.put(lat) else latitudes.put(JSONObject.NULL)
          if (lon != null) longitudes.put(lon) else longitudes.put(JSONObject.NULL)
        }
        ret.put("latitudes", latitudes)
        ret.put("longitudes", longitudes)
        // S6 coarse fallback: per-shot horizontal accuracies (meters)
        // parallel to `paths` (NULL where a shot has no fix or the
        // activity predates the channel). Only an `accuracies` matching
        // the raw shots aligns; older activities omit it and every shot
        // reads NULL (status-only, never a fabricated number).
        val accuraciesRaw = result.data?.getDoubleArrayExtra(BurstCapture.ACCURACIES_EXTRA)
        val accuracies = JSArray()
        for (accuracy in BurstCapture.alignAccuracies(accuraciesRaw, kept)) {
          if (accuracy != null) accuracies.put(accuracy) else accuracies.put(JSONObject.NULL)
        }
        ret.put("accuracies", accuracies)
        // S6 provenance: per-shot shutter times parallel to `paths`
        // (epoch ms, NULL where unknown); omitted on the EXIF-fallback
        // branch below. Only a `taken_at` matching the raw shots aligns;
        // older natives omit it and every shot reads NULL (the TS side
        // falls back to the session-return time).
        val takenAtRaw = result.data?.getLongArrayExtra(CameraXCaptureActivity.EXTRA_TAKEN_AT)
        val takenAt = JSArray()
        if (takenAtRaw != null && takenAtRaw.size == raw.size) {
          for (stamp in BurstCapture.alignTakenAt(takenAtRaw, kept)) {
            if (stamp != null) takenAt.put(stamp) else takenAt.put(JSONObject.NULL)
          }
        } else {
          for (i in aligned.paths.indices) takenAt.put(JSONObject.NULL)
        }
        ret.put("takenAt", takenAt)
      } else {
        for (i in raw.indices) {
          if (!kept[i]) continue
          val path = raw[i]
          array.put(path)
          val location = try {
            if (CameraCapture.hasLocation(File(path))) "written" else "none"
          } catch (_: Exception) {
            "none"
          }
          locations.put(location)
        }
      }
      ret.put("paths", array)
      ret.put("locations", locations)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("$tag failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @ActivityCallback
  fun onDocumentSessionResult(invoke: Invoke, result: ActivityResult) {
    resolveSessionResult(invoke, result, emptyMessage = "No se capturó ninguna página", tag = "onDocumentSessionResult")
  }

  private var pendingPhotoFile: String? = null

  @Command
  fun capturePhoto(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        requestPermissionForAliases(arrayOf("camera"), invoke, "onPhotoPermissionResult")
        return
      }
      doCapturePhoto(invoke)
    } catch (e: Exception) {
      Logger.error("capturePhoto failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @PermissionCallback
  fun onPhotoPermissionResult(invoke: Invoke) {
    try {
      if (!cameraGranted()) {
        invoke.reject("Permiso de cámara denegado")
        return
      }
      doCapturePhoto(invoke)
    } catch (e: Exception) {
      Logger.error("onPhotoPermissionResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  private fun doCapturePhoto(invoke: Invoke) {
    val file = CameraCapture.newPhotoFile(activity, "photo")
    pendingPhotoFile = file.absolutePath
    val gpsEnabled = readGpsEnabled(invoke)
    val intent = Intent(activity, CameraXCaptureActivity::class.java)
      .putExtra(CameraXCaptureActivity.EXTRA_OUTPUT_PATH, file.absolutePath)
      .putExtra(CameraXCaptureActivity.EXTRA_GPS_ENABLED, gpsEnabled)
      .putExtra(CameraXCaptureActivity.EXTRA_LANG, readCameraLang(invoke))
    startActivityForResult(invoke, intent, "onPhotoResult")
  }

  @ActivityCallback
  fun onPhotoResult(invoke: Invoke, result: ActivityResult) {
    val path = pendingPhotoFile
    pendingPhotoFile = null
    try {
      if (result.resultCode != Activity.RESULT_OK || path == null) {
        if (path != null) {
          try { File(path).delete() } catch (_: Exception) {}
          // T15 P2: a discarded capture keeps no preview behind.
          try { ThumbCache.invalidate(activity.cacheDir, File(path).name) } catch (_: Exception) {}
        }
        val err = result.data?.getStringExtra(CameraXCaptureActivity.EXTRA_ERROR)
        invoke.reject(err ?: "Captura cancelada")
        return
      }
      val file = File(path)
      if (!file.exists() || file.length() == 0L) {
        try { file.delete() } catch (_: Exception) {}
        // T15 P2: a discarded capture keeps no preview behind.
        try { ThumbCache.invalidate(activity.cacheDir, file.name) } catch (_: Exception) {}
        invoke.reject("No se pudo tomar la foto")
        return
      }
      val reported = result.data?.getStringExtra(CameraXCaptureActivity.EXTRA_LOCATION)
      val location = when (reported) {
        GpsLocation.LOCATION_WRITTEN -> "written"
        // S6 coarse fallback: an approximate single shot keeps its
        // status (the milder banner); collapsing it to the EXIF read
        // would claim "written" (the coarse write keeps location).
        GpsLocation.LOCATION_APPROXIMATE -> "approximate"
        else -> {
          // Fallback to EXIF when the activity predates the location extra.
          if (CameraCapture.hasLocation(file)) "written" else "none"
        }
      }
      val ret = JSObject()
      ret.put("path", file.absolutePath)
      ret.put("location", location)
      // R6 S6 fix behind the EXIF write (absent = no fix, GPS off or
      // stale natives omit the extras).
      val lat = result.data?.getDoubleExtra(CameraXCaptureActivity.EXTRA_LATITUDE, Double.NaN)
        ?: Double.NaN
      val lon = result.data?.getDoubleExtra(CameraXCaptureActivity.EXTRA_LONGITUDE, Double.NaN)
        ?: Double.NaN
      if (GpsLocation.isFixCoord(lat) && GpsLocation.isFixCoord(lon)) {
        ret.put("latitude", lat)
        ret.put("longitude", lon)
        // S6 coarse fallback: single-shot horizontal accuracy (meters);
        // absent without a fix, with GPS off, or when the activity
        // predates the extra (older natives omit it: null, never zero).
        if (result.data?.hasExtra(BurstCapture.ACCURACY_EXTRA) == true) {
          val accuracy = result.data?.getDoubleExtra(BurstCapture.ACCURACY_EXTRA, Double.NaN)
            ?: Double.NaN
          if (accuracy.isFinite() && accuracy >= 0.0) {
            ret.put("accuracy", accuracy)
          }
        }
      }
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("onPhotoResult failed: ${e.message}")
      invoke.reject("No se pudo tomar la foto")
    }
  }

  @Command
  fun thumbnailPhoto(invoke: Invoke) {
    val args = invoke.getArgs()
    val arg = args.getString("path", null)
    if (arg.isNullOrEmpty()) {
      invoke.reject("Falta la ruta de la foto")
      return
    }
    val maxDim = if (args.isNull("maxDimension")) Thumbnails.DEFAULT_MAX_DIMENSION
      else args.optInt("maxDimension", Thumbnails.DEFAULT_MAX_DIMENSION)
    Thread {
      try {
        val src = CameraCapture.resolveEditableFile(activity, arg)
        if (src == null) {
          invoke.reject("No se encontró la foto")
          return@Thread
        }
        val thumb = Thumbnails.make(src, activity.cacheDir, maxDim)
        val ret = JSObject()
        ret.put("path", thumb.file.absolutePath)
        ret.put("width", thumb.width)
        ret.put("height", thumb.height)
        invoke.resolve(ret)
      } catch (e: ImageEdit.EditFailure) {
        invoke.reject(e.message ?: "No se pudo generar la miniatura")
      } catch (e: Exception) {
        Logger.error("thumbnailPhoto failed: ${e.message}")
        invoke.reject("No se pudo generar la miniatura")
      }
    }.apply { isDaemon = true; start() }
  }

  @Command
  fun editPhoto(invoke: Invoke) {    val args = invoke.getArgs()
    val srcArg = args.getString("srcPath", null)
    if (srcArg.isNullOrEmpty()) {
      invoke.reject("Falta la ruta de la foto")
      return
    }
    val rotation = args.optInt("rotationDegrees", 0)
    val straighten = args.optDouble("straightenDegrees", 0.0)
    val quality = args.optInt("quality", ImageEdit.DEFAULT_QUALITY)
    val requestedGps = try { args.getBoolean("gpsEnabled", false) } catch (_: Exception) { false }
    val gpsEnabled = GpsLocation.effectiveGps(requestedGps, nativeGpsEnabled(), fineLocationGranted())
    val filterArg = try { args.getString("filter", null) } catch (_: Exception) { null }
    val dewarpRequested = try { args.optBoolean("dewarp", false) } catch (_: Exception) { false }
    val editMlMode = try { args.getString("mlMode", null) } catch (_: Exception) { null }
    // T30-B S6: the background auto path keeps the geometric edit
    // when the flatten fails (silent fallback); the manual path
    // rejects so the editor can say the flatten failed.
    val dewarpBestEffort = try { args.optBoolean("dewarpBestEffort", false) } catch (_: Exception) { false }
    // T26 S5/S6: the aspect guard sizes the final warp only for
    // model-path quads (the autosave passes true exactly then);
    // classic, manual and old callers keep the legacy sizing.
    val aspectGuard = try { args.optBoolean("aspectGuard", false) } catch (_: Exception) { false }
    val crop = args.optJSONObject("crop")?.let { obj ->
      ImageEdit.CropRect(
        x = obj.optDouble("x", 0.0),
        y = obj.optDouble("y", 0.0),
        width = obj.optDouble("width", 0.0),
        height = obj.optDouble("height", 0.0)
      )
    }
    val quad = args.optJSONObject("quad")?.let { obj ->
      fun point(key: String): EditMath.NPoint? {
        val nested = obj.optJSONObject(key) ?: return null
        return EditMath.NPoint(nested.optDouble("x", -1.0), nested.optDouble("y", -1.0))
      }
      val points = listOfNotNull(point("topLeft"), point("topRight"), point("bottomRight"), point("bottomLeft"))
      if (points.size != 4) null else points
    }
    Thread {
      try {
        val src = CameraCapture.resolveEditableFile(activity, srcArg)
        if (src == null) {
          invoke.reject("No se encontró la foto")
          return@Thread
        }
        val dest = ImageEdit.newEditFile(CameraCapture.photosDir(activity))
        val filter = try {
          EditFilter.parse(filterArg)
        } catch (e: ImageEdit.EditFailure) {
          invoke.reject(e.message ?: "Filtro no válido")
          return@Thread
        }
        val result = ImageEdit.apply(
          src = src,
          dest = dest,
          crop = crop,
          quad = quad,
          rotationDegrees = rotation,
          straightenDegrees = straighten,
          quality = quality,
          preserveGpsFrom = if (GpsLocation.shouldKeepLocationForEdit(gpsEnabled)) src else null,
          filter = filter,
          guardAspect = aspectGuard
        )
        // T12 B: page dewarp as a reversible edit step (after
        // perspective/rotation, before the response): the derived file
        // is re-encoded from the dewarped pixels, the original is only
        // read, and the EXIF location policy matches ImageEdit (strip
        // + copy when GPS is on). «Restablecer» drops it with the rest
        // of the params. A dewarp the native side cannot run rejects
        // naming its gate (R3-02: Advanced mode off vs the model
        // missing, see `dewarpUnavailableError`); a failed inference keeps
        // the geometric edit instead of writing a guess.
        var outWidth = result.width
        var outHeight = result.height
        var outBytes = result.bytes
        var dewarpAppliedOut = false
        var dewarpProvenanceOut: FlattenedDerived? = null
        if (dewarpRequested) {
          val dewarper = neuralDewarpModel(editMlMode)
          if (dewarper == null) {
            try { dest.delete() } catch (_: Exception) { }
            // T15 P2: a discarded derived file keeps no preview behind.
            try { ThumbCache.invalidate(activity.cacheDir, dest.name) } catch (_: Exception) { }
            // R3-02: name the blocking gate (Advanced mode off vs the
            // model missing) so the editor offers the right recovery.
            invoke.reject(dewarpUnavailableError(editMlMode))
            return@Thread
          }
          val flat = flattenDerived(dest, dewarper, quality)
          if (flat == null) {
            // T30-B S6: the background auto path passes
            // `dewarpBestEffort` and keeps the geometric edit when the
            // flatten fails (silent fallback, logged); the manual path
            // rejects so the editor can say the flatten failed.
            if (dewarpBestEffort) {
              Log.i(DEWARP_TAG, "best-effort fallback: geometric edit kept")
            } else {
              try { dest.delete() } catch (_: Exception) { }
              // T15 P2: a discarded derived file keeps no preview behind.
              try { ThumbCache.invalidate(activity.cacheDir, dest.name) } catch (_: Exception) { }
              invoke.reject(DEWARP_ERR_FAILED)
              return@Thread
            }
          } else {
            outWidth = flat.w
            outHeight = flat.h
            outBytes = dest.length()
            dewarpAppliedOut = true
            dewarpProvenanceOut = flat
          }
          try {
            scheduleNeuralRelease()
          } catch (_: Exception) {
          }
          // The fresh dewarp encode carries no EXIF: re-apply the
          // same location policy as the geometric edit above.
          ImageEdit.stripLocation(dest)
          if (GpsLocation.shouldKeepLocationForEdit(gpsEnabled)) {
            try {
              CameraCapture.copyLocation(src, dest)
            } catch (_: Exception) {
            }
          }
        }
        val ret = JSObject()
        ret.put("path", dest.absolutePath)
        ret.put("width", outWidth)
        ret.put("height", outHeight)
        ret.put("bytes", outBytes)
        ret.put("location", if (CameraCapture.hasLocation(dest)) "written" else "none")
        // T30-B S6: the flatten provenance for `processing.dewarp`
        // (model id/version/sha that actually ran, tau/margin on the
        // grid path); absent unless the flatten applied.
        ret.put("dewarpApplied", dewarpAppliedOut)
        if (dewarpProvenanceOut != null) {
          ret.put("dewarpModelId", dewarpProvenanceOut.modelId)
          ret.put("dewarpModelVersion", dewarpProvenanceOut.modelVersion)
          ret.put("dewarpModelSha256", dewarpProvenanceOut.modelSha256)
          if (dewarpProvenanceOut.tau != null) ret.put("dewarpTau", dewarpProvenanceOut.tau)
          if (dewarpProvenanceOut.margin != null) ret.put("dewarpMargin", dewarpProvenanceOut.margin)
        }
        invoke.resolve(ret)
      } catch (e: ImageEdit.EditFailure) {
        invoke.reject(e.message ?: "No se pudo editar la foto")
      } catch (e: Exception) {
        Logger.error("editPhoto failed: ${e.message}")
        invoke.reject("No se pudo editar la foto")
      }
    }.apply { isDaemon = true; start() }
  }

  /**
   * T12 B: re-encodes a geometric derived file through UVDoc (never
   * throws into the caller: null means keep/reject upstream).
   *
   * T30-B S5/S6: with the grid weights (`UvDocDewarper.GRID_MODEL_VERSION`)
   * the flatten is the frozen A7 variant (`PageDewarpA7.flattenPage`:
   * 10 % paper pad -> grid inference at the capped size -> bilinear
   * grid upsample -> full-resolution remap -> tau = 0.90 rectangle
   * crop, no remap back); with the legacy weights it is the plain
   * capped dewarp like before. The derived bitmap is decoded at the
   * A7 working resolution, dewarped, and re-encoded at [quality] over
   * the same file through a temp file + atomic rename (JD-A-008: a
   * failed encode never touches the geometric fallback). Logs one
   * `EntropiaDewarp` timing line per run via [dewarpLogLine]
   * (release-visible INFO, no paths). Returns the flattened
   * size plus the provenance, or null on any failure.
   */
  private data class FlattenedDerived(
    val w: Int,
    val h: Int,
    val modelId: String,
    val modelVersion: String,
    val modelSha256: String,
    val tau: Double?,
    val margin: Double?
  )

  private fun flattenDerived(dest: File, dewarper: UvDocDewarper, quality: Int): FlattenedDerived? {
    // T58 S4/S8: the whole UVDoc stage (working decode, inference,
    // remap, re-encode) holds the single shared permit: concurrent
    // `edit_photo` threads queue here instead of overlapping their
    // inferences and output bitmaps (L127). The geometric
    // `ImageEdit.apply` above stays parallel, as does OCR.
    return dewarpGate.run { try {
      // JD-A-007/JD-B-001: decode at the bounded A7 working size (the
      // padded frame fits `PageDewarpA7.WORKING_MAX_PIXELS`); the
      // bitmap is recycled before the flatten allocates.
      val decoded = decodeWorkingPixels(dest) ?: return null
      val q = quality.coerceIn(1, 100)
      val t0 = System.nanoTime()
      if (dewarper.modelVersion == UvDocDewarper.GRID_MODEL_VERSION) {
        val flat7 = PageDewarpA7.flattenPage(
          decoded.pixels, decoded.w, decoded.h,
          PageDewarpA7.GridInfer { argb, gw, gh -> dewarper.inferGrid(argb, gw, gh) }
        ) ?: return null
        // JD-A-008: the geometric fallback is only replaced by a
        // complete JPEG (temp file + atomic rename).
        if (!encodeReplacing(dest, flat7.pixels, flat7.w, flat7.h, q)) return null
        Log.i(DEWARP_TAG, dewarpLogLine((System.nanoTime() - t0) / 1_000_000, flat7.inferMs, flat7.w, flat7.h))
        FlattenedDerived(
          flat7.w, flat7.h,
          dewarper.modelId, dewarper.modelVersion, dewarper.modelSha256,
          PageDewarpA7.TAU, PageDewarpA7.MARGIN_FRAC
        )
      } else {
        val dewarped = dewarper.dewarp(decoded.pixels, decoded.w, decoded.h) ?: return null
        if (!encodeReplacing(dest, dewarped.pixels, dewarped.w, dewarped.h, q)) return null
        Log.i(DEWARP_TAG, dewarpLogLine((System.nanoTime() - t0) / 1_000_000, dewarped.inferMs, dewarped.w, dewarped.h))
        FlattenedDerived(
          dewarped.w, dewarped.h,
          dewarper.modelId, dewarper.modelVersion, dewarper.modelSha256,
          null, null
        )
      }
    } catch (_: Exception) {
      null
    } catch (_: OutOfMemoryError) {
      null
    } }
  }

  private class WorkingPixels(val pixels: IntArray, val w: Int, val h: Int)

  /**
   * JD-A-007/JD-B-001: decodes [src] at the A7 working size
   * (`PageDewarpA7.sourceWorkingSize`) — power-of-two `inSampleSize`
   * plus exact density scaling in the decoder, so neither a 12 MP nor
   * a 108 MP frame inflates beyond the cap — and returns its pixels
   * with the bitmap already recycled. Null on any failure.
   */
  private fun decodeWorkingPixels(src: File): WorkingPixels? {
    var bitmap: android.graphics.Bitmap? = null
    return try {
      bitmap = decodeDownscaled(src, workingDecodeLongEdge(src), exactLongEdge = true) ?: return null
      val w = bitmap.width
      val h = bitmap.height
      if (w <= 0 || h <= 0) return null
      val pixels = IntArray(w * h)
      bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
      WorkingPixels(pixels, w, h)
    } catch (_: Exception) {
      null
    } catch (_: OutOfMemoryError) {
      null
    } finally {
      try {
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
      } catch (_: Exception) {
      }
    }
  }

  /** JPEG-encodes [pixels] over [dest] only on success (JD-A-008). */
  private fun encodeReplacing(dest: File, pixels: IntArray, w: Int, h: Int, quality: Int): Boolean {
    var flat: android.graphics.Bitmap? = null
    return try {
      flat = android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        ?: return false
      val bmp = flat
      writeReplacing(dest) { stream ->
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, stream)
      }
    } catch (_: Exception) {
      false
    } catch (_: OutOfMemoryError) {
      false
    } finally {
      try {
        if (flat != null && !flat.isRecycled) flat.recycle()
      } catch (_: Exception) {
      }
    }
  }

  /**
   * T30-B S5 / JD-B-001: decode long side for the A7 working resolution
   * from the file bounds (never throws; falls back to the model cap):
   * the long side of `PageDewarpA7.sourceWorkingSize`, so the padded
   * frame fits the pixel cap.
   */
  private fun workingDecodeLongEdge(src: File): Int {
    return try {
      val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
      android.graphics.BitmapFactory.decodeFile(src.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return UvDocDewarper.MAX_SIDE
      val (w, h) = PageDewarpA7.sourceWorkingSize(bounds.outWidth, bounds.outHeight)
      maxOf(w, h).coerceAtLeast(1)
    } catch (_: Exception) {
      UvDocDewarper.MAX_SIDE
    }
  }

  // ------------------------------------------------------------------
  // T12 B S5: curvature evaluation for the «Página curva detectada»
  // suggestion chip (pure gate, no model, no writes). Replays the
  // current geometric params into a temp derived file through the SAME
  // ImageEdit path as the editor autosave, then measures the lite
  // proxy ([UvDocGate.pageMetricsLite]). Advisory only: the user
  // confirms before any dewarp. Never throws into the UI.
  // ------------------------------------------------------------------

  /** Reads the shared geometric args of `edit_photo` (quad wins over crop). */
  private fun geometricArgs(args: org.json.JSONObject): GeometricEdit {
    val rotation = args.optInt("rotationDegrees", 0)
    val straighten = args.optDouble("straightenDegrees", 0.0)
    val crop = args.optJSONObject("crop")?.let { obj ->
      ImageEdit.CropRect(
        x = obj.optDouble("x", 0.0),
        y = obj.optDouble("y", 0.0),
        width = obj.optDouble("width", 0.0),
        height = obj.optDouble("height", 0.0)
      )
    }
    val quad = args.optJSONObject("quad")?.let { obj ->
      fun point(key: String): EditMath.NPoint? {
        val nested = obj.optJSONObject(key) ?: return null
        return EditMath.NPoint(nested.optDouble("x", -1.0), nested.optDouble("y", -1.0))
      }
      val points = listOfNotNull(point("topLeft"), point("topRight"), point("bottomRight"), point("bottomLeft"))
      if (points.size != 4) null else points
    }
    return GeometricEdit(rotation, straighten, crop, quad)
  }

  private data class GeometricEdit(
    val rotationDegrees: Int,
    val straightenDegrees: Double,
    val crop: ImageEdit.CropRect?,
    val quad: List<EditMath.NPoint>?
  )

  @Command
  fun evaluateCurvature(invoke: Invoke) {
    val args = invoke.getArgs()
    val srcArg = try { args.getString("path", null) } catch (_: Exception) { null }
    if (srcArg.isNullOrEmpty()) {
      invoke.reject("Falta la ruta de la foto")
      return
    }
    val geo = try {
      geometricArgs(args)
    } catch (_: Exception) {
      invoke.reject("Parámetros no válidos")
      return
    }
    Thread {
      var tmp: File? = null
      var bitmap: android.graphics.Bitmap? = null
      try {
        val src = CameraCapture.resolveEditableFile(activity, srcArg)
        if (src == null) {
          invoke.reject("No se encontró la foto")
          return@Thread
        }
        tmp = File.createTempFile("curvature-", ".jpg", activity.cacheDir)
        try {
          ImageEdit.apply(
            src = src,
            dest = tmp,
            crop = geo.crop,
            quad = geo.quad,
            rotationDegrees = geo.rotationDegrees,
            straightenDegrees = geo.straightenDegrees,
            quality = 90,
            preserveGpsFrom = null,
            filter = EditFilter.ORIGINAL
          )
        } catch (e: ImageEdit.EditFailure) {
          invoke.reject(e.message ?: "No se pudo evaluar la curvatura")
          return@Thread
        }
        bitmap = decodeDownscaled(tmp, UvDocGate.MEASURE_LONG_EDGE * 2)
        if (bitmap == null) {
          invoke.reject("No se pudo leer la foto")
          return@Thread
        }
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) {
          invoke.reject("No se pudo leer la foto")
          return@Thread
        }
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val metrics = UvDocGate.pageMetricsLite(pixels, w, h)
        val ret = JSObject()
        ret.put("nlines", metrics.nlines)
        ret.put("bow", metrics.bow)
        ret.put("angvar", metrics.angvar)
        ret.put("tilt", metrics.tilt)
        ret.put("kink", metrics.kink)
        ret.put("coverage", metrics.coverage)
        ret.put("curved", UvDocGate.isCurved(metrics))
        invoke.resolve(ret)
      } catch (e: Exception) {
        Logger.error("evaluateCurvature failed: ${e.message}")
        try {
          invoke.reject("No se pudo evaluar la curvatura")
        } catch (_: Exception) {
        }
      } finally {
        try {
          if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        } catch (_: Exception) {
        }
        try {
          tmp?.delete()
        } catch (_: Exception) {
        }
      }
    }.apply { isDaemon = true; start() }
  }

  // ------------------------------------------------------------------
  // T40 S6/S7: on-demand text recognition over one absolute image path
  // (the same file the editor reads). No mode gate (D1): only the ORT
  // T50 S6/S7: on-demand text recognition over one absolute image path
  // (the same file the editor reads). No mode gate (D1): only the ORT
  // runtime and the installed model gate it. The optional `model` arg
  // picks the weights (`"ocr"` default | `"ocr-fast"`); an unknown
  // value rejects with OCR_ERR_FAILED, a model that is not installed
  // with OCR_ERR_NOT_INSTALLED (same literals as today). Runs on a
  // background thread like `edit_photo` (never the plugin thread),
  // releases its session through the idle-release mechanism, and logs
  // one `EntropiaOcr` line per run (with the model id). Rejects exactly
  // `OCR_ERR_NOT_INSTALLED` (model missing or runtime unavailable) and
  // `OCR_ERR_FAILED` (bad model value, inference failure or unreadable
  // image). The receipt modelId/modelVersion/modelSha256 reflect the
  // model that ran (`"<det-sha>+<rec-sha>"`).
  // ------------------------------------------------------------------

  @Command
  fun recognizeText(invoke: Invoke) {
    val arg = try {
      invoke.getArgs().getString("path", null)
    } catch (_: Exception) {
      null
    }
    if (arg.isNullOrEmpty()) {
      invoke.reject(OCR_ERR_FAILED)
      return
    }
    // T50 S4: optional model pick; unknown values reject as failures,
    // never a guess (pure resolution, JVM-tested).
    val modelId = try {
      NeuralSettings.resolveOcrModelId(invoke.getArgs().getString("model", null))
    } catch (_: Exception) {
      NeuralSettings.OCR_MODEL_ID
    }
    if (modelId == null) {
      invoke.reject(OCR_ERR_FAILED)
      return
    }
    Thread {
      var bitmap: android.graphics.Bitmap? = null
      try {
        val src = CameraCapture.resolveEditableFile(activity, arg)
        if (src == null) {
          invoke.reject(OCR_ERR_FAILED)
          return@Thread
        }
        val runtimeAvailable = try {
          OnnxEngine.isRuntimeAvailable()
        } catch (_: Exception) {
          false
        }
        val spec = try {
          modelStore.activeSpec(modelId)
        } catch (_: Exception) {
          null
        }
        val recName = OcrEngine.recFileNameFor(modelId)
        val dictName = OcrEngine.dictFileNameFor(modelId)
        val detFile = try {
          modelStore.activeFile(modelId, OcrEngine.DET_FILE_NAME)
        } catch (_: Exception) {
          null
        }
        val recFile = try {
          modelStore.activeFile(modelId, recName)
        } catch (_: Exception) {
          null
        }
        val vocab = try {
          modelStore.activeFile(modelId, dictName)
            ?.let { OcrEngine.loadVocab(it) }
        } catch (_: Exception) {
          null
        }
        if (spec == null || detFile == null || recFile == null || vocab == null ||
          !NeuralSettings.shouldUseOcr(runtimeAvailable, true)
        ) {
          invoke.reject(OCR_ERR_NOT_INSTALLED)
          return@Thread
        }
        val detSha = spec.files.find { it.name == detFile.name }?.sha256
        val recSha = spec.files.find { it.name == recFile.name }?.sha256
        if (detSha == null || recSha == null) {
          invoke.reject(OCR_ERR_NOT_INSTALLED)
          return@Thread
        }
        // T56 S4/S8: capped decode with the EXIF orientation baked (the text
        // must read upright): long side capped at
        // [OcrEngine.DECODE_MAX_LONG_EDGE] via inSampleSize + exact density
        // scale (see `decodeDownscaled`), det+rec run on that, and the boxes
        // are mapped back to the ORIGINAL page coordinates below — the
        // receipt keeps the original size, as the contract and UI expect.
        val origSize = orientedOriginalSize(src)
        bitmap = decodeDownscaled(src, OcrEngine.DECODE_MAX_LONG_EDGE, exactLongEdge = true)
        if (bitmap == null) {
          invoke.reject(OCR_ERR_FAILED)
          return@Thread
        }
        val dw = bitmap.width
        val dh = bitmap.height
        if (dw <= 0 || dh <= 0) {
          invoke.reject(OCR_ERR_FAILED)
          return@Thread
        }
        // T57 S4: the receipt keeps the original oriented size from the
        // decoder bounds pass ([orientedOriginalSize] reads the same bounds
        // + orientation the decode above baked), so boxes map back to
        // full-page coordinates. When that read failed the size is truly
        // unknowable — keep the decoded size but say so loudly instead of
        // silently reporting decode-space boxes as original-space.
        val receipt = OcrEngine.receiptSize(origSize, dw, dh)
        if (receipt.usedDecodeFallback) {
          Log.w(OCR_TAG, "recognize_text: original size unknown for ${src.name}; reporting decode size ${dw}x${dh}")
        }
        val origW = receipt.w
        val origH = receipt.h
        val (scaleX, scaleY) = OcrEngine.decodeScales(origW, origH, dw, dh)
        val pixels = IntArray(dw * dh)
        bitmap.getPixels(pixels, 0, dw, 0, 0, dw, dh)
        // Item 2 S4 (T56: the decode is capped at 2560 long side, so the
        // Bitmap is ~dw*dh*4 B dead after this copy) — recycle it now
        // instead of at the end of the run so it never sits next to the
        // IntArray copy (a 12 MP page used to peak at ~100 MB+; capped to
        // 4.9 MP it peaks at ~40 MB). The engine only ever sees `pixels`,
        // so the decoded bytes (and the bench parity) are bit-identical.
        try {
          bitmap.recycle()
        } catch (_: Exception) {
        }
        bitmap = null
        val engine = OcrEngine(
          detFile = detFile,
          detSha256 = detSha,
          recFile = recFile,
          recSha256 = recSha,
          vocab = vocab,
          modelId = spec.id,
          modelVersion = spec.version,
          modelSha256 = OcrEngine.combinedSha256(detSha, recSha)
        )
        val result = engine.recognize(pixels, dw, dh)
        if (result == null) {
          // Item 3 S4: a failed run may still have cached the det
          // session — join the same idle release as the success path
          // instead of leaking until the next success (or onDestroy).
          try {
            scheduleNeuralRelease()
          } catch (_: Exception) {
          }
          invoke.reject(OCR_ERR_FAILED)
          return@Thread
        }
        // T56 S4: back-map every line box to the ORIGINAL page coordinates.
        // The engine ran on the capped decode, so its boxes live in decode
        // space; the receipt keeps the original size (contract + UI expect
        // full-page coordinates, e.g. overlays on the original photo).
        val mappedLines = result.lines.map { line ->
          OcrEngine.Line(line.text, line.score, OcrEngine.mapBoxToOriginal(line.box, scaleX, scaleY))
        }
        try {
          scheduleNeuralRelease()
        } catch (_: Exception) {
        }
        Log.i(OCR_TAG, ocrLogLine(spec.id, result.ms, result.detMs, result.recMs, mappedLines.size, origW, origH, result.truncated))
        val ret = JSObject()
        ret.put("text", result.text)
        val lines = JSArray()
        for (line in mappedLines) {
          val entry = JSObject()
          entry.put("text", line.text)
          entry.put("score", line.score.toDouble())
          val box = JSArray()
          for (v in line.box) box.put(v.toDouble())
          entry.put("box", box)
          lines.put(entry)
        }
        ret.put("lines", lines)
        ret.put("width", origW)
        ret.put("height", origH)
        ret.put("modelId", spec.id)
        ret.put("modelVersion", spec.version)
        ret.put("modelSha256", engine.modelSha256)
        ret.put("ms", result.ms)
        ret.put("truncated", result.truncated)
        invoke.resolve(ret)
      } catch (e: Exception) {
        Logger.error("recognizeText failed: ${e.message}")
        try {
          invoke.reject(OCR_ERR_FAILED)
        } catch (_: Exception) {
        }
      } catch (_: OutOfMemoryError) {
        Logger.error("recognizeText failed: out of memory")
        try {
          invoke.reject(OCR_ERR_FAILED)
        } catch (_: Exception) {
        }
      } finally {
        try {
          if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
        } catch (_: Exception) {
        }
      }
    }.apply { isDaemon = true; start() }
  }

  // ------------------------------------------------------------------
  // T10 S6c: automatic corner suggestion (pure Kotlin, no OpenCV/ONNX).
  // Decodes a downscaled copy (long edge ~640 px, inSampleSize + baked
  // EXIF orientation consistently with ImageEdit), runs CornerDetect off
  // the main thread, and returns the preloaded handles plus confidence.
  // A null quad means no page-like quad cleared the floor: the UI starts
  // from the inset default. Never auto-applies: the user must tap Apply.
  // ------------------------------------------------------------------

  @Command
  fun suggestCorners(invoke: Invoke) {
    val arg = try {
      invoke.getArgs().getString("path", null)
    } catch (_: Exception) {
      null
    }
    if (arg.isNullOrEmpty()) {
      invoke.reject("Falta la ruta de la foto")
      return
    }
    Thread {
      try {
        val src = CameraCapture.resolveEditableFile(activity, arg)
        if (src == null) {
          invoke.reject("No se encontró la foto")
          return@Thread
        }
        val bitmap = decodeDownscaled(src, CornerDetect.TARGET_LONG_EDGE)
        if (bitmap == null) {
          invoke.reject("No se pudo leer la foto")
          return@Thread
        }
        try {
          val w = bitmap.width
          val h = bitmap.height
          if (w <= 0 || h <= 0) {
            invoke.reject("No se pudo leer la foto")
            return@Thread
          }
          val pixels = IntArray(w * h)
          bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
          val result = CornerDetect.suggest(pixels, w, h)
          val ret = JSObject()
          if (result == null) {
            // No quad clears the floor: omit it so Rust decodes None
            // and the UI falls back to the inset default.
            ret.put("confidence", 0.0)
          } else {
            fun point(x: Double, y: Double): JSObject {
              val o = JSObject()
              o.put("x", x)
              o.put("y", y)
              return o
            }
            val q = JSObject()
            q.put("topLeft", point(result.quad[0].x, result.quad[0].y))
            q.put("topRight", point(result.quad[1].x, result.quad[1].y))
            q.put("bottomRight", point(result.quad[2].x, result.quad[2].y))
            q.put("bottomLeft", point(result.quad[3].x, result.quad[3].y))
            ret.put("quad", q)
            ret.put("confidence", result.confidence)
          }
          invoke.resolve(ret)
        } finally {
          try {
            if (!bitmap.isRecycled) bitmap.recycle()
          } catch (_: Exception) {
          }
        }
      } catch (e: Exception) {
        Logger.error("suggestCorners failed: ${e.message}")
        invoke.reject("No se pudo sugerir las esquinas")
      }
    }.apply { isDaemon = true; start() }
  }

  /**
   * Downscaled decode for the corner suggestion: long edge ~[longEdge]
   * px via `inSampleSize`, EXIF orientation baked into the pixels exactly
   * like `ImageEdit.apply` (oriented-original consistency for the quad).
   */
  private fun decodeDownscaled(
    src: File,
    longEdge: Int,
    exactLongEdge: Boolean = false
  ): android.graphics.Bitmap? {
    return try {
      val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
      android.graphics.BitmapFactory.decodeFile(src.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
      var sampleSize = 1
      val longest = maxOf(bounds.outWidth, bounds.outHeight)
      while (longest / (sampleSize * 2) >= longEdge) sampleSize *= 2
      // JD-B-001: `exactLongEdge` finishes the power-of-two sampling
      // with decoder density scaling, so the result's long side is
      // [longEdge] (not up to 2x it) without a second full bitmap.
      val sampledLong = (longest + sampleSize - 1) / sampleSize
      val opts = android.graphics.BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        if (exactLongEdge && longEdge > 0 && sampledLong > longEdge) {
          inScaled = true
          inDensity = sampledLong
          inTargetDensity = longEdge
        }
      }
      var bitmap = android.graphics.BitmapFactory.decodeFile(src.absolutePath, opts)
        ?: return null
      val orientation = try {
        androidx.exifinterface.media.ExifInterface(src.absolutePath).getAttributeInt(
          androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
          androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
        )
      } catch (_: Exception) {
        androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
      }
      val matrix = android.graphics.Matrix()
      when (orientation) {
        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> matrix.preRotate(180f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE -> {
          matrix.preRotate(90f)
          matrix.preScale(-1f, 1f)
        }
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> matrix.preRotate(90f)
        androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE -> {
          matrix.preRotate(270f)
          matrix.preScale(-1f, 1f)
        }
        androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> matrix.preRotate(270f)
        else -> return bitmap
      }
      val baked = android.graphics.Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      if (baked !== bitmap) try { bitmap.recycle() } catch (_: Exception) { }
      baked
    } catch (_: Exception) {
      null
    } catch (_: OutOfMemoryError) {
      null
    }
  }

  /**
   * T56 S4: oriented original page size (what a full decode would give)
   * from the EXIF bounds without decoding pixels — the swap follows the
   * same orientation baked by [decodeDownscaled] (transpose/90/transverse/
   * 270 swap axes; mirrors/flips/180 keep them). Null when the bounds or
   * the EXIF cannot be read; the caller then falls back to the decoded
   * size (identity scale) instead of rejecting. Never throws.
   */
  private fun orientedOriginalSize(src: File): Pair<Int, Int>? {
    return try {
      val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
      android.graphics.BitmapFactory.decodeFile(src.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
      val orientation = try {
        androidx.exifinterface.media.ExifInterface(src.absolutePath).getAttributeInt(
          androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
          androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
        )
      } catch (_: Exception) {
        androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
      }
      val swap = orientation == androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSPOSE ||
        orientation == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 ||
        orientation == androidx.exifinterface.media.ExifInterface.ORIENTATION_TRANSVERSE ||
        orientation == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270
      OcrEngine.orientedSize(bounds.outWidth, bounds.outHeight, swap)
    } catch (_: Exception) {
      null
    }
  }

  // ------------------------------------------------------------------
  // T6 Export (S2f): share/save the v1 package from cache/export/.
  // FileProvider for the share sheet, SAF ACTION_CREATE_DOCUMENT for
  // save, 1 MiB streaming copy. The zip is NOT deleted when the share
  // sheet returns; it stays until the receipt is confirmed or the user
  // deletes it (T7).
  // ------------------------------------------------------------------

  /** T6 export dir inside the app cache, and the streaming buffer for SAF copies. */
  private val exportDirName = "export"
  private val ioChunk = 1024 * 1024

  /** Only our own export zips inside `cacheDir/export/`, no traversal. */
  private fun resolveExportFile(arg: String?): File? {
    if (!isExportFileName(arg)) return null
    return try {
      val base = File(activity.cacheDir, exportDirName).canonicalPath
      val candidate = File(File(activity.cacheDir, exportDirName), arg).canonicalPath
      if (!candidate.startsWith(base + File.separator)) null else File(candidate)
    } catch (_: Exception) {
      null
    }
  }

  private var pendingExportSave: String? = null

  /**
   * T33 S7: opens an https URL in the system browser (privacy policy
   * in Ajustes). Https-only: anything else is rejected before touching
   * the browser (see `OpenUrl.isAllowedUrl`). `FLAG_ACTIVITY_NEW_TASK`
   * keeps the launch safe from a non-activity context.
   */
  @Command
  fun openUrl(invoke: Invoke) {
    try {
      val url = invoke.getArgs().getString("url", null)
      if (!OpenUrl.isAllowedUrl(url)) {
        invoke.reject(OpenUrl.OPEN_URL_ERR_INVALID)
        return
      }
      val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      activity.startActivity(view)
      invoke.resolve()
    } catch (e: android.content.ActivityNotFoundException) {
      Logger.error("openUrl: no browser: ${e.message}")
      invoke.reject(OpenUrl.OPEN_URL_ERR_FAILED)
    } catch (e: Exception) {
      Logger.error("openUrl failed: ${e.message}")
      invoke.reject(OpenUrl.OPEN_URL_ERR_FAILED)
    }
  }

  /**
   * I8 (b): opens the app's page in the system settings so the user
   * can unblock a denied permission. The package URI keeps it on our
   * own page, never another app's; the TS side (`PermissionScreen`)
   * keeps its manual steps as the fallback when this rejects.
   */
  @Command
  fun openAppSettings(invoke: Invoke) {
    try {
      val view = Intent(
        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.fromParts("package", activity.packageName, null)
      ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      activity.startActivity(view)
      invoke.resolve()
    } catch (e: android.content.ActivityNotFoundException) {
      Logger.error("openAppSettings: no settings: ${e.message}")
      invoke.reject("No se pudieron abrir los ajustes")
    } catch (e: Exception) {
      Logger.error("openAppSettings failed: ${e.message}")
      invoke.reject("No se pudieron abrir los ajustes")
    }
  }

  @Command
  fun shareExport(invoke: Invoke) {
    try {
      val fileName = invoke.getArgs().getString("fileName", null)
      val zip = resolveExportFile(fileName)
      if (zip == null || !zip.exists() || zip.length() == 0L) {
        invoke.reject("No se encontró el paquete para compartir")
        return
      }
      val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", zip)
      val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
      activity.startActivity(Intent.createChooser(send, "Compartir paquete"))
      invoke.resolve()
    } catch (e: Exception) {
      Logger.error("shareExport failed: ${e.message}")
      invoke.reject("No se pudo compartir el paquete")
    }
  }

  @Command
  fun saveExport(invoke: Invoke) {
    try {
      val fileName = invoke.getArgs().getString("fileName", null)
      val zip = resolveExportFile(fileName)
      if (zip == null || !zip.exists() || zip.length() == 0L) {
        invoke.reject("No se encontró el paquete para guardar")
        return
      }
      pendingExportSave = zip.absolutePath
      val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "application/zip"
        putExtra(Intent.EXTRA_TITLE, zip.name)
      }
      // No resolveActivity() pre-check: on Android 11+ package visibility
      // hides the system document picker without a <queries> entry, so the
      // check reported «no picker» on a phone that has one (phase-0 fix).
      try {
        startActivityForResult(invoke, intent, "onSaveExportResult")
      } catch (e: android.content.ActivityNotFoundException) {
        pendingExportSave = null
        Logger.error("saveExport: no document picker: ${e.message}")
        invoke.reject("No hay selector de archivos disponible")
      }
    } catch (e: Exception) {
      pendingExportSave = null
      Logger.error("saveExport failed: ${e.message}")
      invoke.reject("No se pudo guardar el paquete")
    }
  }

  @ActivityCallback
  fun onSaveExportResult(invoke: Invoke, result: ActivityResult) {
    val zipPath = pendingExportSave
    pendingExportSave = null
    val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
    if (uri == null) {
      invoke.reject("Guardado cancelado")
      return
    }
    val zip = if (zipPath != null) File(zipPath) else null
    if (zip == null || !zip.exists() || zip.length() == 0L) {
      invoke.reject("No se encontró el paquete para guardar")
      return
    }
    Thread {
      try {
        var bytes = 0L
        val start = SystemClock.elapsedRealtime()
        val output = activity.contentResolver.openOutputStream(uri)
        if (output == null) {
          invoke.reject("No se pudo abrir el destino elegido")
          return@Thread
        }
        output.buffered(ioChunk).use { out ->
          zip.inputStream().buffered(ioChunk).use { input ->
            val chunk = ByteArray(ioChunk)
            while (true) {
              val n = input.read(chunk)
              if (n < 0) break
              out.write(chunk, 0, n)
              bytes += n
            }
            out.flush()
          }
        }
        val ret = JSObject()
        ret.put("bytesWritten", bytes)
        ret.put("elapsedMs", SystemClock.elapsedRealtime() - start)
        invoke.resolve(ret)
      } catch (e: Exception) {
        Logger.error("onSaveExportResult failed: ${e.message}")
        invoke.reject("No se pudo guardar el paquete")
      }
    }.apply { isDaemon = true; start() }
  }

  /** Only files inside the recordings dir, never segments or sidecars. */
  private fun resolveInRecordings(arg: String): File? {
    return try {
      resolveTranscribableAudio(activity.filesDir, arg)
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
      resumeSegment = null,
      interruptions = previous?.interruptions.orEmpty()
    )
    SessionStore.write(updated)
    return updated
  }

  // ------------------------------------------------------------------
  // S9d: automatic correction after capture (perspective, deskew,
  // margin trim). A single daemon executor runs one job at a time off
  // the main thread; each job is keyed (page/item id) and cancelable
  // when the page/item is deleted. The job computes the params only:
  // the TS side applies them through the SAME path as the editor
  // autosave (edit_photo from the ORIGINAL + addEdited/registerFile +
  // setEditState), so the editor opens with those params and
  // «Restablecer» undoes them. A failure just leaves the original.
  // ------------------------------------------------------------------

  private val autoCorrectExecutor: java.util.concurrent.ExecutorService =
    java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
      Thread(runnable, "auto-correct").apply { isDaemon = true }
    }

  private val autoCorrectJobs =
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.Future<*>>()

  @Command
  fun autoCorrect(invoke: Invoke) {
    val arg = try {
      invoke.getArgs().getString("path", null)
    } catch (_: Exception) {
      null
    }
    if (arg.isNullOrEmpty()) {
      Log.i(AUTO_CORRECT_TAG, "enqueue none reason=missing-path")
      invoke.reject("Falta la ruta de la foto")
      return
    }
    val jobKey = try {
      invoke.getArgs().getString("jobKey", null)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
      null
    } ?: arg
    Log.i(AUTO_CORRECT_TAG, "enqueue job=$jobKey path=${File(arg).name}")
    val slot = arrayOfNulls<java.util.concurrent.Future<*>>(1)
    val task = Runnable {
      try {
        val src = CameraCapture.resolveEditableFile(activity, arg)
        if (src == null) {
          Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=src-missing")
          invoke.reject("No se encontró la foto")
          return@Runnable
        }
        if (Thread.currentThread().isInterrupted) {
          Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=cancelled-before-decode")
          return@Runnable
        }
        // Two decodes: the <= 800 px one feeds detection (R9b
        // field-calibrated scale: scores are scale-sensitive), the ~1600
        // px one feeds the R9c gradient refinement and the measure warp
        // (supersampled); the warp output stays capped at
        // MEASURE_LONG_EDGE inside warpQuad.
        val bitmap = decodeDownscaled(src, AutoCorrect.MEASURE_LONG_EDGE)
        if (bitmap == null) {
          Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=decode-failed")
          invoke.reject("No se pudo leer la foto")
          return@Runnable
        }
        val refBitmap = decodeDownscaled(src, AutoCorrect.REFINE_LONG_EDGE)
        try {
          val w = bitmap.width
          val h = bitmap.height
          if (w <= 0 || h <= 0) {
            Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=decode-failed")
            invoke.reject("No se pudo leer la foto")
            return@Runnable
          }
          val pixels = IntArray(w * h)
          bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
          // The refine decode is optional: without it detection still
          // corrects, only the gradient tightening is skipped.
          var refPixels: IntArray? = null
          var refW = 0
          var refH = 0
          if (refBitmap != null && refBitmap.width > 0 && refBitmap.height > 0) {
            refW = refBitmap.width
            refH = refBitmap.height
            refPixels = IntArray(refW * refH)
            refBitmap.getPixels(refPixels, 0, refW, 0, 0, refW, refH)
          }
          // R9c S9a: focal length in pixels of the refine/warp decode
          // for the known-f aspect (null keeps the unknown-f path).
          val focalPx = try {
            ImageEdit.readFocalPixels(src, if (refW > 0) refW else w, if (refH > 0) refH else h)
          } catch (_: Exception) {
            null
          }
          // T6 S7 phase-1c: the neural orientation only runs when the
          // mode, the per-feature toggle, the ORT runtime and the
          // installed model all agree (NeuralSettings); anything else
          // passes null, i.e. the classic pipeline exactly like today.
          // T5/T6 S5-S6: same gate for the page-corner model
          // (`ml.pageCorners` + docquadnet-256); Classic mode and a
          // missing model stay null, i.e. byte-identical to today.
          val orientationModel = neuralOrientationModel(invoke)
          val cornerModel = neuralCornerModel(invoke)
          // D6 step 3: the «Recorte automático» slider level (1..5,
          // default 3) travels like `ml.pageCorners`; missing on old
          // callers means 3 (the current measured gates). The policy
          // only matters with a corner model (null paths ignore it).
          val cropLevelRaw = try {
            invoke.getArgs().optInt("mlCropLevel", NeuralSettings.CROP_LEVEL_DEFAULT)
          } catch (_: Exception) {
            NeuralSettings.CROP_LEVEL_DEFAULT
          }
          val cropLevel = NeuralSettings.parseCropLevel(cropLevelRaw.toString())
          // T27 S5-S8: the preset table follows the ACTIVE corner model
          // version (the spec that actually runs): v4 weights select the
          // T27 user-decided table, v3 weights the v3 table, legacy weights
          // (or classic mode, where
          // the policy is ignored) keep the legacy table byte-identical.
          val cornerModelVersion = try {
            modelStore.activeSpec(NeuralSettings.CORNER_MODEL_ID)?.version
          } catch (_: Exception) {
            null
          }
          val cropPolicy = AutoCorrect.CropPolicy.fromLevel(cropLevel, cornerModelVersion)
          var result = AutoCorrect.correct(
            pixels, w, h, focalPx, refPixels, refW, refH,
            orientationModel = orientationModel,
            cornerModel = cornerModel,
            cropPolicy = cropPolicy
          )
          // T30-B S5/S7: automatic flatten decision (frozen A7 variant,
          // after the quad + orientation + deskew steps; never in
          // Simple/Classic/Smart mode). Needs Advanced mode, the
          // Settings switch, the ORT runtime, the GRID weights and an
          // applied page quad. The flatten itself runs in `edit_photo`
          // (shared with the manual path); failures there fall back
          // to the non-flattened result silently.
          try {
            val mlModeRaw = try {
              invoke.getArgs().getString("mlMode", null)
            } catch (_: Exception) {
              null
            }
            val flattenAutoOn = try {
              invoke.getArgs().optBoolean("mlFlattenAuto", true)
            } catch (_: Exception) {
              true
            }
            val gridSpec = try {
              modelStore.activeSpec(NeuralSettings.DEWARP_MODEL_ID)
                ?.takeIf { it.version == UvDocDewarper.GRID_MODEL_VERSION }
            } catch (_: Exception) {
              null
            }
            val runtimeAvailable = try {
              OnnxEngine.isRuntimeAvailable()
            } catch (_: Exception) {
              false
            }
            if (result.quad != null && gridSpec != null &&
              NeuralSettings.shouldAutoFlatten(mlModeRaw, flattenAutoOn, runtimeAvailable, true)
            ) {
              val gridFile = try {
                modelStore.activeFile(gridSpec.id)
              } catch (_: Exception) {
                null
              }
              val gridSha = gridFile?.let { f ->
                gridSpec.files.find { it.name == f.name }?.sha256
              }
              if (gridSha != null) {
                result = result.copy(
                  dewarpAuto = true,
                  dewarpModelId = gridSpec.id,
                  dewarpModelVersion = gridSpec.version,
                  dewarpModelSha256 = gridSha,
                  dewarpTau = PageDewarpA7.TAU,
                  dewarpMargin = PageDewarpA7.MARGIN_FRAC
                )
              }
            }
          } catch (_: Exception) {
          }
          try {
            if (orientationModel != null || cornerModel != null) scheduleNeuralRelease()
          } catch (_: Exception) {
          }
          if (Thread.currentThread().isInterrupted) {
            Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=cancelled-after-compute")
            return@Runnable
          }
          Log.i(AUTO_CORRECT_TAG, "result job=$jobKey ${AutoCorrect.describe(result)}")
          val ret = JSObject()
          if (result.quad != null) {
            fun point(x: Double, y: Double): JSObject {
              val o = JSObject()
              o.put("x", x)
              o.put("y", y)
              return o
            }
            val q = JSObject()
            q.put("topLeft", point(result.quad[0].x, result.quad[0].y))
            q.put("topRight", point(result.quad[1].x, result.quad[1].y))
            q.put("bottomRight", point(result.quad[2].x, result.quad[2].y))
            q.put("bottomLeft", point(result.quad[3].x, result.quad[3].y))
            ret.put("quad", q)
          }
          ret.put(
            "straightenDegrees",
            EditMath.clampStraighten(result.straightenDegrees, ImageEdit.MAX_STRAIGHTEN_DEGREES)
          )
          // T22 S5/D8: which deskew stage produced the angle (the TS
          // side stores it under processing.straighten).
          ret.put("straightenMethod", result.straightenMethod)
          // R9d: the quarter-turn correction travels as the existing
          // rotationDegrees edit param (the editor shows it,
          // Restablecer undoes it).
          ret.put("rotationDegrees", result.rotationDegrees)
          ret.put("orientationConfidence", result.orientationConfidence)
          if (!result.trim.isZero()) {
            val c = JSObject()
            c.put("x", result.trim.left)
            c.put("y", result.trim.top)
            c.put("width", 1.0 - result.trim.left - result.trim.right)
            c.put("height", 1.0 - result.trim.top - result.trim.bottom)
            ret.put("crop", c)
          }
          ret.put("confidence", result.confidence)
          // T6 S7/D8 phase-1c provenance for edit_state.edit_json
          // (the TS side stores it under processing.orientation).
          ret.put("orientationSource", result.orientationSource)
          if (result.orientationModelId != null) ret.put("orientationModelId", result.orientationModelId)
          if (result.orientationModelVersion != null) {
            ret.put("orientationModelVersion", result.orientationModelVersion)
          }
          if (result.orientationModelSha256 != null) {
            ret.put("orientationModelSha256", result.orientationModelSha256)
          }
          ret.put("orientationProbability", result.orientationProbability)
          // T5c/T9 A: full-frame scope for the rotation-only fallback
          // (absent on the page path and on old natives: TS omits it).
          if (result.orientationScope != null) ret.put("orientationScope", result.orientationScope)
          // B/D8 consulted vote for edit_state.edit_json: recorded even
          // when the vote lost (disagreement veto, S6) or inference
          // failed (rotation/probability then stay absent). Classic
          // mode and old TS callers just miss the keys (all optional).
          ret.put("orientationNeuralConsulted", result.orientationNeuralConsulted)
          if (result.orientationNeuralRotation != null) {
            ret.put("orientationNeuralRotation", result.orientationNeuralRotation)
          }
          if (result.orientationNeuralProbability != null) {
            ret.put("orientationNeuralProbability", result.orientationNeuralProbability)
          }
          // T5/T6 S5-S6/D8 corner provenance for edit_state.edit_json
          // (the TS side stores it under processing.corners). Classic
          // mode and old TS callers just miss the keys (all optional).
          // T9 rescue adds cornerOutsetPct (0 when no rescue applied).
          ret.put("cornerSource", result.cornerSource)
          if (result.cornerModelId != null) ret.put("cornerModelId", result.cornerModelId)
          if (result.cornerModelVersion != null) {
            ret.put("cornerModelVersion", result.cornerModelVersion)
          }
          if (result.cornerModelSha256 != null) {
            ret.put("cornerModelSha256", result.cornerModelSha256)
          }
          ret.put("cornerModelConfidence", result.cornerModelConfidence)
          if (result.cornerAgreementIoU != null) {
            ret.put("cornerAgreementIoU", result.cornerAgreementIoU)
          }
          // T12 A: the abstain candidate (additive): the editor button
          // reads it, the background job ignores it. Classic mode and
          // old callers just miss the keys (all optional).
          if (result.candidateQuad != null) {
            fun cpoint(p: EditMath.NPoint): JSObject {
              val o = JSObject()
              o.put("x", p.x)
              o.put("y", p.y)
              return o
            }
            val cq = JSObject()
            cq.put("topLeft", cpoint(result.candidateQuad[0]))
            cq.put("topRight", cpoint(result.candidateQuad[1]))
            cq.put("bottomRight", cpoint(result.candidateQuad[2]))
            cq.put("bottomLeft", cpoint(result.candidateQuad[3]))
            ret.put("cornerCandidateQuad", cq)
            if (result.candidateSource != null) {
              ret.put("cornerCandidateSource", result.candidateSource)
            }
            ret.put("cornerCandidateConfidence", result.candidateConfidence)
          }
          ret.put("cornerOutsetPct", result.cornerOutsetPct)
          ret.put("cornerConsulted", result.cornerConsulted)
          // T26 S5/S6: aspect-guard provenance (which size estimate won
          // the output size, plus the two compared estimates). Always
          // present ("none" when no quad applied), like straightenMethod.
          ret.put("aspectDecision", result.aspectDecision)
          if (result.aspectProjective != null) ret.put("aspectProjective", result.aspectProjective)
          if (result.aspectEdge != null) ret.put("aspectEdge", result.aspectEdge)
          // D6 step 3: the crop-policy level + measured gates for
          // edit_state.edit_json (TS stores them under
          // processing.corners). Only when a corner model ran: without
          // one the keys stay absent (byte-identical classic path).
          if (cornerModel != null) {
            ret.put("cornerPolicyLevel", cropLevel)
            // T19 S5-S8: preset-table identity for
            // edit_state.edit_json (TS stores it under
            // processing.corners.table), so a later reader knows which
            // calibration produced the stored crop.
            ret.put("cornerPolicyTable", AutoCorrect.tableIdFor(cornerModelVersion))
            ret.put("cornerPolicyAgreementIou", cropPolicy.agreementIou)
            ret.put("cornerPolicyModelConfidence", cropPolicy.modelMinConf)
            if (cropPolicy.highAgreementIou != null) {
              ret.put("cornerPolicyHighAgreementIou", cropPolicy.highAgreementIou)
            }
            if (cropPolicy.rescueThreshold != null) {
              ret.put("cornerPolicyRescueConfidence", cropPolicy.rescueThreshold)
            }
            ret.put("cornerPolicyRescueOutsetPct", cropPolicy.rescueOutsetPct)
            ret.put("cornerPolicyHullOutsetPct", cropPolicy.hullOutsetPct)
          }
          // T30-B S5/S6: automatic flatten decision for
          // edit_state.edit_json (`processing.dewarp`, beside
          // orientation/corners). Absent/false on old callers and
          // outside Advanced auto mode: TS omits the dewarp step.
          ret.put("dewarpAuto", result.dewarpAuto)
          if (result.dewarpModelId != null) ret.put("dewarpModelId", result.dewarpModelId)
          if (result.dewarpModelVersion != null) {
            ret.put("dewarpModelVersion", result.dewarpModelVersion)
          }
          if (result.dewarpModelSha256 != null) {
            ret.put("dewarpModelSha256", result.dewarpModelSha256)
          }
          if (result.dewarpTau != null) ret.put("dewarpTau", result.dewarpTau)
          if (result.dewarpMargin != null) ret.put("dewarpMargin", result.dewarpMargin)
          invoke.resolve(ret)
        } finally {
          try {
            if (!bitmap.isRecycled) bitmap.recycle()
          } catch (_: Exception) {
          }
          try {
            if (refBitmap != null && !refBitmap.isRecycled) refBitmap.recycle()
          } catch (_: Exception) {
          }
        }
      } catch (e: Exception) {
        Logger.error("autoCorrect failed: ${e.message}")
        Log.i(AUTO_CORRECT_TAG, "result job=$jobKey none reason=failed ${e.message}")
        try {
          invoke.reject("No se pudo corregir automáticamente")
        } catch (_: Exception) {
        }
      } finally {
        if (autoCorrectJobs[jobKey] === slot[0]) autoCorrectJobs.remove(jobKey)
      }
    }
    synchronized(autoCorrectJobs) {
      // Same key resubmitted: the older job is stale, drop it.
      autoCorrectJobs.remove(jobKey)?.cancel(true)
      slot[0] = autoCorrectExecutor.submit(task)
      autoCorrectJobs[jobKey] = slot[0]!!
    }
  }

  /**
   * S9d: drop a pending/running auto-correct job, e.g. when its page
   * or item is deleted. Best-effort and always successful: a late
   * native result is ignored by the TS epoch guard in any case.
   */
  @Command
  fun cancelAutoCorrect(invoke: Invoke) {
    try {
      val jobKey = try {
        invoke.getArgs().getString("jobKey", null)
      } catch (_: Exception) {
        null
      }
      val dropped = if (!jobKey.isNullOrEmpty()) autoCorrectJobs.remove(jobKey)?.cancel(true) else null
      Log.i(AUTO_CORRECT_TAG, "cancel job=$jobKey dropped=${dropped ?: false}")
      invoke.resolve()
    } catch (e: Exception) {
      Logger.error("cancelAutoCorrect failed: ${e.message}")
      invoke.reject("No se pudo cancelar la corrección")
    }
  }

  // ------------------------------------------------------------------
  // T6 S7 phase-1c: neural model management + mode gate. One ModelStore
  // rooted at noBackupFilesDir/models (never backed up, never in the
  // APK) and the single OnnxEngine singleton (lazy: untouched until a
  // neural job needs it). Downloads only happen here, on explicit user
  // action from the Models screen, never automatically. Without models
  // (or without ORT) everything behaves like today (classic mode).
  // ------------------------------------------------------------------

  private val modelStore: ModelStore by lazy {
    ModelStore(File(activity.noBackupFilesDir, "models"))
  }

  private val modelExecutor: java.util.concurrent.ExecutorService =
    java.util.concurrent.Executors.newFixedThreadPool(2) { runnable ->
      Thread(runnable, "model-store").apply { isDaemon = true }
    }

  /**
   * R3-001/R2-003 one holder (future, cancel flag, progress) per model
   * id, removed only by its owner (see `ml/ModelJobs.kt`): a restarted
   * download after cancel keeps its own flag and progress, and a stale
   * task's settle path never clears the new job.
   */
  private val modelJobs = ModelJobs()

  /** Idle countdown for the neural session: no onTrimMemory hook exists
   * on the plugin base, so a quiet phone releases the session after
   * this delay (each neural job reschedules it). */
  private val neuralIdleMs = 60_000L
  private val modelIdleScheduler =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "model-idle").apply { isDaemon = true }
    }

  @Volatile
  private var neuralReleaseTask: java.util.concurrent.ScheduledFuture<*>? = null

  private fun scheduleNeuralRelease() {
    try {
      neuralReleaseTask?.cancel(false)
      neuralReleaseTask = modelIdleScheduler.schedule(
        {
          try {
            OnnxEngine.release(NeuralSettings.ORIENTATION_MODEL_ID)
          } catch (_: Exception) {
          }
          try {
            OnnxEngine.release(NeuralSettings.CORNER_MODEL_ID)
          } catch (_: Exception) {
          }
          try {
            OnnxEngine.release(NeuralSettings.DEWARP_MODEL_ID)
          } catch (_: Exception) {
          }
          // T40 S4: both OCR sessions join the same idle release (the
          // det/rec nets run under distinct engine ids, item 1).
          try {
            OcrEngine.releaseSessions(NeuralSettings.OCR_MODEL_ID)
          } catch (_: Exception) {
          }
          // T50 S4: the fast sessions join the same idle release (the
          // tiny det/rec nets run under distinct engine ids).
          try {
            OcrEngine.releaseSessions(NeuralSettings.OCR_FAST_MODEL_ID)
          } catch (_: Exception) {
          }
        },
        neuralIdleMs,
        java.util.concurrent.TimeUnit.MILLISECONDS
      )
    } catch (_: Exception) {
    }
  }

  /** Best-effort release when the plugin goes down (idle timeout covers
   * the rest). Never throws. */
  override fun onDestroy() {
    try {
      neuralReleaseTask?.cancel(false)
    } catch (_: Exception) {
    }
    try {
      OnnxEngine.releaseAll()
    } catch (_: Exception) {
    }
    super.onDestroy()
  }

  /**
   * T6 S7 phase-1c mode gate: the effective ml settings travel from
   * Settings like `gpsEnabled` does (`mlMode` string, `mlDocOrientation`
   * bool, both missing on old callers = classic). Returns the neural
   * orientation model when every gate holds, null (= classic) otherwise.
   * Never throws: any failure means classic.
   */
  private fun neuralOrientationModel(invoke: Invoke): AutoCorrect.OrientationModel? {
    return try {
      val args = invoke.getArgs()
      val mlMode = try {
        args.getString("mlMode", null)
      } catch (_: Exception) {
        null
      }
      val featureOn = try {
        args.optBoolean("mlDocOrientation", true)
      } catch (_: Exception) {
        true
      }
      // R2-002 resolve the runtime and the installed file first, then a
      // single gate call with the real values (no literal stand-ins).
      val runtimeAvailable = try {
        OnnxEngine.isRuntimeAvailable()
      } catch (_: Exception) {
        false
      }
      val spec = ModelCatalog.byId(NeuralSettings.ORIENTATION_MODEL_ID) ?: return null
      val file = modelStore.installedFile(spec.id)
      if (!NeuralSettings.shouldUseNeural(mlMode, featureOn, runtimeAvailable, file != null)) {
        return null
      }
      val modelFile = file ?: return null
      val sha = spec.files.find { it.name == modelFile.name }?.sha256 ?: return null
      DocOrientationClassifier(
        modelFile = modelFile,
        modelId = spec.id,
        modelVersion = spec.version,
        modelSha256 = sha
      )
    } catch (_: Exception) {
      null
    }
  }

  /**
   * T5/T6 S5-S7: Smart/Advanced gate for the page-corner model. The
   * effective ml settings travel from Settings like `gpsEnabled` does
   * (`mlMode` string, `mlPageCorners` bool, both missing on old callers
   * = classic). Returns the DocQuad-backed corner model when every gate
   * holds, null (= classic) otherwise. Never throws: any failure means
   * classic.
   *
   * T18 S4/S6: resolves the weights via `ModelStore.activeSpec` /
   * `activeFile`, so a verified legacy install keeps working until the
   * user explicitly updates; the detector (and the provenance) carries
   * the version/sha that actually ran.
   */
  private fun neuralCornerModel(invoke: Invoke): AutoCorrect.CornerModel? {
    return try {
      val args = invoke.getArgs()
      val mlMode = try {
        args.getString("mlMode", null)
      } catch (_: Exception) {
        null
      }
      val featureOn = try {
        args.optBoolean("mlPageCorners", true)
      } catch (_: Exception) {
        true
      }
      val runtimeAvailable = try {
        OnnxEngine.isRuntimeAvailable()
      } catch (_: Exception) {
        false
      }
      val active = try {
        modelStore.activeSpec(NeuralSettings.CORNER_MODEL_ID)
      } catch (_: Exception) {
        null
      } ?: return null
      val file = try {
        modelStore.activeFile(active.id)
      } catch (_: Exception) {
        null
      }
      if (!NeuralSettings.shouldUseCorners(mlMode, featureOn, runtimeAvailable, file != null)) {
        return null
      }
      val modelFile = file ?: return null
      val sha = active.files.find { it.name == modelFile.name }?.sha256 ?: return null
      DocQuadDetector(
        modelFile = modelFile,
        modelId = active.id,
        modelVersion = active.version,
        modelSha256 = sha
      )
    } catch (_: Exception) {
      null
    }
  }

  /**
   * T12 B S5/S7: Advanced-mode gate for the page-dewarp model. The
   * effective ml mode travels from Settings like `gpsEnabled` does
   * (`mlMode` string, missing on old callers = classic = no dewarp).
   * Returns the UVDoc dewarper when Advanced mode, the ORT runtime
   * and the installed file all agree, null (= geometric edit only)
   * otherwise. Never throws: any failure means no dewarp.
   *
   * T30-B S4/S6: resolves the weights via `ModelStore.activeSpec` /
   * `activeFile`, so verified legacy (`3bcf535`) weights keep backing
   * the manual «Aplanar página» path until the user explicitly
   * updates; the dewarper (and the provenance) carries the version
   * that actually runs. The automatic flatten requires the grid
   * weights (see `UvDocDewarper.GRID_MODEL_VERSION`) and is skipped
   * without them.
   */
  private fun neuralDewarpModel(mlMode: String?): UvDocDewarper? {
    return try {
      val runtimeAvailable = try {
        OnnxEngine.isRuntimeAvailable()
      } catch (_: Exception) {
        false
      }
      val active = try {
        modelStore.activeSpec(NeuralSettings.DEWARP_MODEL_ID)
      } catch (_: Exception) {
        null
      } ?: return null
      val file = try {
        modelStore.activeFile(active.id)
      } catch (_: Exception) {
        null
      }
      if (!NeuralSettings.shouldUseDewarp(mlMode, runtimeAvailable, file != null)) {
        return null
      }
      val modelFile = file ?: return null
      val sha = active.files.find { it.name == modelFile.name }?.sha256 ?: return null
      UvDocDewarper(
        modelFile = modelFile,
        modelId = active.id,
        modelVersion = active.version,
        modelSha256 = sha
      )
    } catch (_: Exception) {
      null
    }
  }

  /**
   * R2-010 one catalog row for `list_models`: status plus the partial
   * progress (replaces the old `Triple`, whose Elvis/`>` precedence
   * trap read the live total through a shared id key). T18 adds the
   * update channel: `updateAvailable` when verified legacy weights are
   * on disk while the current revision is not, with `installedVersion`
   * naming the weights that actually back inference.
   */
  private data class ModelStatusView(
    val status: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val updateAvailable: Boolean = false,
    val installedVersion: String? = null
  )

  private fun modelStatusView(id: String): ModelStatusView {
    val spec = ModelCatalog.byId(id) ?: return ModelStatusView("notInstalled", 0L, 0L)
    // R2-003 progress comes from the current holder only: a stale
    // task writes to its own holder, never to a shared id key.
    val live = modelJobs.get(id)
    // T18 S4/S6: the legacy install keeps inference working while the
    // current revision is missing; report it as installed + update.
    val update = try {
      modelStore.updateAvailable(id)
    } catch (_: Exception) {
      false
    }
    val installedVer = try {
      modelStore.installedVersion(id)
    } catch (_: Exception) {
      null
    }
    return when (val status = modelStore.status(id)) {
      is app.tauri.capture.ml.ModelStatus.Installed ->
        ModelStatusView("installed", spec.totalBytes, spec.totalBytes, false, installedVer)
      is app.tauri.capture.ml.ModelStatus.Partial -> {
        val done = live?.bytesDone ?: status.bytesDone
        val total = live?.totalBytes?.takeIf { it > 0L } ?: status.total
        ModelStatusView("partial", done, total, update, installedVer)
      }
      is app.tauri.capture.ml.ModelStatus.Corrupt ->
        if (update) ModelStatusView("installed", spec.totalBytes, spec.totalBytes, true, installedVer)
        else ModelStatusView("corrupt", 0L, spec.totalBytes, false, installedVer)
      is app.tauri.capture.ml.ModelStatus.NotInstalled -> {
        if (live != null) ModelStatusView("partial", live.bytesDone, live.totalBytes, update, installedVer)
        else if (update) ModelStatusView("installed", spec.totalBytes, spec.totalBytes, true, installedVer)
        else ModelStatusView("notInstalled", 0L, spec.totalBytes, false, null)
      }
    }
  }

  /**
   * R2-009 reads the `id` arg shared by every model command (null when
   * absent or unreadable; the caller rejects with [MODEL_ERR_NOT_FOUND]).
   */
  private fun modelIdArg(invoke: Invoke): String? {
    return try {
      invoke.getArgs().getString("id", null)
    } catch (_: Exception) {
      null
    }
  }

  @Command
  fun listModels(invoke: Invoke) {
    try {
      val array = JSArray()
      for (spec in ModelCatalog.all) {
        val view = modelStatusView(spec.id)
        val entry = JSObject()
        entry.put("id", spec.id)
        entry.put("version", spec.version)
        entry.put("task", spec.task)
        entry.put("displayName", spec.displayName)
        entry.put("tier", spec.tier.name.lowercase(java.util.Locale.US))
        entry.put("format", spec.format)
        entry.put("license", spec.license)
        entry.put("licenseUrl", spec.licenseUrl)
        entry.put("sourceUrl", spec.sourceUrl)
        val files = JSArray()
        for (file in spec.files) {
          val f = JSObject()
          f.put("name", file.name)
          f.put("bytes", file.bytes)
          f.put("sha256", file.sha256)
          files.put(f)
        }
        entry.put("files", files)
        entry.put("status", view.status)
        entry.put("bytesDone", view.bytesDone)
        entry.put("totalBytes", view.totalBytes)
        entry.put("updateAvailable", view.updateAvailable)
        if (view.installedVersion != null) entry.put("installedVersion", view.installedVersion)
        array.put(entry)
      }
      val ret = JSObject()
      ret.put("models", array)
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("listModels failed: ${e.message}")
      invoke.reject(MODEL_ERR_LIST)
    }
  }

  private fun downloadOutcomeJson(outcome: app.tauri.capture.ml.DownloadResult): JSObject {
    val ret = JSObject()
    when (outcome) {
      is app.tauri.capture.ml.DownloadResult.Installed -> ret.put("status", "installed")
      is app.tauri.capture.ml.DownloadResult.Cancelled -> {
        ret.put("status", "cancelled")
        ret.put("bytesDone", outcome.bytesDone)
      }
      is app.tauri.capture.ml.DownloadResult.ChecksumMismatch -> ret.put("status", "checksumMismatch")
      is app.tauri.capture.ml.DownloadResult.Failed -> {
        ret.put("status", "failed")
        ret.put("reason", outcome.reason)
      }
    }
    return ret
  }

  /** Maps a technical store failure to the readable message the UI shows. */
  private fun readableDownloadFailure(reason: String): String {
    return when {
      reason.contains("busy") -> MODEL_ERR_BUSY
      // R1: the new weights verified but do not load — the old ones
      // stay active, so the message must say that (es+en in errors.ts).
      reason.contains("failed to load") -> MODEL_ERR_MODEL_LOAD
      else -> MODEL_ERR_DOWNLOAD
    }
  }

  @Command
  fun downloadModel(invoke: Invoke) {
    val id = modelIdArg(invoke)
    val spec = if (id.isNullOrEmpty()) null else ModelCatalog.byId(id)
    if (spec == null) {
      invoke.reject(MODEL_ERR_NOT_FOUND)
      return
    }
    // R2-003 the holder owns this attempt: only a live job blocks a
    // restart, and only this holder's finish clears the slot.
    val job = modelJobs.start(spec.id)
    if (job == null) {
      invoke.reject(MODEL_ERR_BUSY)
      return
    }
    job.totalBytes = spec.totalBytes
    val task = Runnable {
      try {
        // ModelStore.download blocks; it runs on the model executor
        // (never the main thread) and honors the holder's cancel flag.
        // Progress lands on the owner holder, never on a shared id key,
        // so a stale task cannot overwrite a restarted job's progress.
        val outcome = modelStore.download(
          spec.id,
          { done, total ->
            job.bytesDone = done
            job.totalBytes = total
          },
          job.cancel
        )
        // T15 P2: settle through the finished outcome first — a
        // finished install wins over a late cancel (the flag may land
        // after the last byte verified; cancelling an
        // already-installed model must not report `cancelled`).
        val settled = app.tauri.capture.ml.settleDownloadOutcome(
          outcome,
          Thread.currentThread().isInterrupted || job.cancel.get(),
          job.bytesDone
        )
        if (settled is app.tauri.capture.ml.DownloadResult.Cancelled) {
          val ret = JSObject()
          ret.put("status", "cancelled")
          ret.put("bytesDone", settled.bytesDone)
          invoke.resolve(ret)
          return@Runnable
        }
        val resolved = when (settled) {
          is app.tauri.capture.ml.DownloadResult.Failed -> {
            val ret = JSObject()
            ret.put("status", "failed")
            ret.put("reason", readableDownloadFailure(settled.reason))
            ret
          }
          else -> downloadOutcomeJson(settled)
        }
        invoke.resolve(resolved)
      } catch (e: Exception) {
        Logger.error("downloadModel failed: ${e.message}")
        if (job.cancel.get()) {
          try {
            val ret = JSObject()
            ret.put("status", "cancelled")
            ret.put("bytesDone", job.bytesDone)
            invoke.resolve(ret)
          } catch (_: Exception) {
          }
        } else {
          try {
            invoke.reject(MODEL_ERR_DOWNLOAD)
          } catch (_: Exception) {
          }
        }
      } finally {
        // Identity-guarded: a restart after cancel owns the slot now,
        // so this stale settle path must not clear the new holder.
        modelJobs.finish(spec.id, job)
      }
    }
    try {
      job.future = modelExecutor.submit(task)
    } catch (e: Exception) {
      Logger.error("downloadModel submit failed: ${e.message}")
      modelJobs.finish(spec.id, job)
      invoke.reject(MODEL_ERR_DOWNLOAD)
    }
  }

  /**
   * T6 S7: drops a pending/running `download_model` job (best-effort,
   * always resolves; the job reports `cancelled` and keeps its `.part`
   * for a later resume).
   */
  @Command
  fun cancelModelDownload(invoke: Invoke) {
    try {
      val id = modelIdArg(invoke)
      if (!id.isNullOrEmpty()) {
        // R2-003 frees the slot with the old holder flagged, so a
        // restart claims a fresh holder the stale task cannot clear.
        modelJobs.cancel(id)
      }
      invoke.resolve()
    } catch (e: Exception) {
      Logger.error("cancelModelDownload failed: ${e.message}")
      invoke.resolve()
    }
  }

  @Command
  fun deleteModel(invoke: Invoke) {
    try {
      val id = modelIdArg(invoke)
      if (id.isNullOrEmpty() || ModelCatalog.byId(id) == null) {
        invoke.reject(MODEL_ERR_NOT_FOUND)
        return
      }
      if (modelJobs.isBusy(id)) {
        invoke.reject(MODEL_ERR_BUSY)
        return
      }
      val ret = JSObject()
      ret.put("deleted", modelStore.delete(id))
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("deleteModel failed: ${e.message}")
      invoke.reject(MODEL_ERR_DELETE)
    }
  }

  private var pendingInstallModelId: String? = null

  /**
   * T6 S7/D11: installs one model from a user-picked file through SAF
   * (`ACTION_OPEN_DOCUMENT`, mirroring save/export): the picked stream
   * must match the catalog sha256 exactly, otherwise the install
   * reports `checksumMismatch`. No network involved. Only single-file
   * models are supported for now (the phase-1 catalog has one).
   */
  @Command
  fun installModelFromFile(invoke: Invoke) {
    try {
      val id = modelIdArg(invoke)
      val spec = if (id.isNullOrEmpty()) null else ModelCatalog.byId(id)
      if (spec == null) {
        invoke.reject(MODEL_ERR_NOT_FOUND)
        return
      }
      if (spec.files.size != 1) {
        invoke.reject(MODEL_ERR_MULTI_FILE)
        return
      }
      if (modelJobs.isBusy(spec.id)) {
        invoke.reject(MODEL_ERR_BUSY)
        return
      }
      pendingInstallModelId = spec.id
      val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
      }
      try {
        startActivityForResult(invoke, intent, "onInstallModelResult")
      } catch (e: android.content.ActivityNotFoundException) {
        pendingInstallModelId = null
        Logger.error("installModelFromFile: no document picker: ${e.message}")
        invoke.reject(MODEL_ERR_NO_PICKER)
      }
    } catch (e: Exception) {
      pendingInstallModelId = null
      Logger.error("installModelFromFile failed: ${e.message}")
      invoke.reject(MODEL_ERR_INSTALL)
    }
  }

  @ActivityCallback
  fun onInstallModelResult(invoke: Invoke, result: ActivityResult) {
    val id = pendingInstallModelId
    pendingInstallModelId = null
    val spec = if (id.isNullOrEmpty()) null else ModelCatalog.byId(id)
    val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
    if (spec == null || uri == null) {
      invoke.reject(MODEL_ERR_CANCELLED)
      return
    }
    val file = spec.files.single()
    modelExecutor.submit {
      try {
        val stream = activity.contentResolver.openInputStream(uri)
        if (stream == null) {
          invoke.reject(MODEL_ERR_READ_FILE)
          return@submit
        }
        val outcome = try {
          stream.use { modelStore.installFromStream(spec.id, file.name, it) }
        } catch (e: Exception) {
          Logger.error("onInstallModelResult failed: ${e.message}")
          invoke.reject(MODEL_ERR_INSTALL)
          return@submit
        }
        val resolved = downloadOutcomeJson(outcome)
        // R1: the install path resolves the raw reason; translate the
        // load-check marker to the user-facing literal (mapped to
        // es+en in `errors.ts`, pinned in `errors.test.ts`).
        if (outcome is app.tauri.capture.ml.DownloadResult.Failed &&
          outcome.reason.contains("failed to load")
        ) {
          try {
            resolved.put("reason", MODEL_ERR_MODEL_LOAD)
          } catch (_: Exception) {
          }
        }
        invoke.resolve(resolved)
      } catch (e: Exception) {
        Logger.error("onInstallModelResult failed: ${e.message}")
        try {
          invoke.reject(MODEL_ERR_INSTALL)
        } catch (_: Exception) {
        }
      }
    }
  }

  private var pendingInstallFilesModelId: String? = null

  /**
   * T53 S4/S7: installs a multi-file model from user-picked files
   * through SAF (`ACTION_OPEN_DOCUMENT` with multi selection, mirroring
   * save/export): every picked file is matched to the catalog by name
   * (exact catalog file name, else the original HF file name when the
   * catalog renames it) and each match installs through the
   * hashed/atomic `ModelStore.installFromStream` (size AND sha256
   * verified; wrong bytes read `checksumMismatch`). Unknown names are
   * skipped and reported, never installed. Verified siblings stay on
   * disk (resumable): picking the missing files later completes the
   * model, which reads usable only when every catalog file verifies.
   * Single-file models keep the `installModelFromFile` path untouched.
   */
  @Command
  fun installModelFilesFromPicker(invoke: Invoke) {
    try {
      val id = modelIdArg(invoke)
      val spec = if (id.isNullOrEmpty()) null else ModelCatalog.byId(id)
      if (spec == null) {
        invoke.reject(MODEL_ERR_NOT_FOUND)
        return
      }
      if (modelJobs.isBusy(spec.id)) {
        invoke.reject(MODEL_ERR_BUSY)
        return
      }
      pendingInstallFilesModelId = spec.id
      val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
      }
      try {
        startActivityForResult(invoke, intent, "onInstallModelFilesResult")
      } catch (e: android.content.ActivityNotFoundException) {
        pendingInstallFilesModelId = null
        Logger.error("installModelFilesFromPicker: no document picker: ${e.message}")
        invoke.reject(MODEL_ERR_NO_PICKER)
      }
    } catch (e: Exception) {
      pendingInstallFilesModelId = null
      Logger.error("installModelFilesFromPicker failed: ${e.message}")
      invoke.reject(MODEL_ERR_INSTALL)
    }
  }

  @ActivityCallback
  fun onInstallModelFilesResult(invoke: Invoke, result: ActivityResult) {
    val id = pendingInstallFilesModelId
    pendingInstallFilesModelId = null
    val spec = if (id.isNullOrEmpty()) null else ModelCatalog.byId(id)
    val uris = collectPickerUris(result)
    if (spec == null || uris.isEmpty()) {
      invoke.reject(MODEL_ERR_CANCELLED)
      return
    }
    modelExecutor.submit {
      try {
        val unknown = mutableListOf<String>()
        var hadMismatch = false
        var firstFailure: String? = null
        for (uri in uris) {
          val displayName = pickerDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            ?: "file"
          val candidates = ModelStore.resolveInstallCandidates(spec, displayName)
          if (candidates.isEmpty()) {
            if (!unknown.contains(displayName)) unknown.add(displayName)
            continue
          }
          val outcome = installPickedFile(spec, candidates, uri)
          when (outcome) {
            is app.tauri.capture.ml.DownloadResult.Installed -> Unit
            is app.tauri.capture.ml.DownloadResult.ChecksumMismatch -> hadMismatch = true
            is app.tauri.capture.ml.DownloadResult.Failed -> {
              if (firstFailure == null) firstFailure = outcome.reason
            }
            is app.tauri.capture.ml.DownloadResult.Cancelled -> {
              // `installFromStream` never cancels; treat it as a failure.
              if (firstFailure == null) firstFailure = MODEL_ERR_INSTALL
            }
          }
        }
        val missing = try {
          modelStore.missingFiles(spec.id)
        } catch (_: Exception) {
          spec.files.map { it.name }
        }
        val nowInstalled = spec.files.map { it.name }.filter { !missing.contains(it) }
        val status = installFilesStatus(missing.isEmpty(), hadMismatch, firstFailure != null)
        val ret = JSObject()
        ret.put("status", status)
        val installedArr = JSArray()
        for (name in nowInstalled) installedArr.put(name)
        ret.put("installed", installedArr)
        val missingArr = JSArray()
        for (name in missing) missingArr.put(name)
        ret.put("missing", missingArr)
        val unknownArr = JSArray()
        for (name in unknown) unknownArr.put(name)
        ret.put("unknown", unknownArr)
        if (status == "failed") {
          val reason = firstFailure ?: MODEL_ERR_INSTALL
          // R1: same load-check translation as the single-file path.
          ret.put(
            "reason",
            if (reason.contains("failed to load")) MODEL_ERR_MODEL_LOAD else reason
          )
        }
        invoke.resolve(ret)
      } catch (e: Exception) {
        Logger.error("onInstallModelFilesResult failed: ${e.message}")
        try {
          invoke.reject(MODEL_ERR_INSTALL)
        } catch (_: Exception) {
        }
      }
    }
  }

  // ------------------------------------------------------------------
  // T5 S4/S5/S6: on-demand interview transcription (Moonshine + Silero
  // VAD + optional pyannote/WeSpeaker diarization, all on-device).
  // `transcribe_interview` pre-checks models/audio and fires the
  // foreground service (never blocks the plugin thread); progress and
  // the result-or-error poll via `transcription_status`, cancellation
  // via `cancel_transcription`. Rejections and the `error` status use
  // the stable [TranscriptionErrors] codes (`models_missing` carries
  // the missing ids after a colon), which `transcription.ts` maps to
  // i18n keys. No event stream: polling `status` is the contract.
  // ------------------------------------------------------------------

  @Command
  fun transcribeInterview(invoke: Invoke) {
    val itemId = try {
      invoke.getArgs().getString("itemId", null)
    } catch (_: Exception) {
      null
    }
    val audioPath = try {
      invoke.getArgs().getString("audioPath", null)
    } catch (_: Exception) {
      null
    }
    val diarize = try {
      invoke.getArgs().optBoolean("diarize", false)
    } catch (_: Exception) {
      false
    }
    // D5: modest item-id shape (store key, never a path) and
    // canonical confinement to recordings (absolute, traversal,
    // symlink escape and .segment.aac all reject as unreadable).
    if (itemId.isNullOrEmpty() || audioPath.isNullOrEmpty() || !isValidTranscriptionItemId(itemId)) {
      invoke.reject(TranscriptionErrors.INTERNAL)
      return
    }
    val want = transcriptionModelIds(diarize)
    val missing = want.filter { id ->
      try {
        modelStore.activeSpec(id) == null
      } catch (_: Exception) {
        true
      }
    }
    if (missing.isNotEmpty()) {
      invoke.reject(TranscriptionErrors.MODELS_MISSING + ":" + missing.joinToString(","))
      return
    }
    val file = try {
      resolveTranscribableAudio(activity.filesDir, audioPath)
    } catch (_: Exception) {
      null
    }
    if (file == null || !file.isFile || !file.canRead()) {
      invoke.reject(TranscriptionErrors.AUDIO_UNREADABLE)
      return
    }
    // D3: atomic reservation ahead of the intent; a second quick
    // start rejects busy synchronously instead of resolving started.
    val held = try {
      TranscriptionController.tryReserve()
    } catch (_: Throwable) {
      false
    }
    if (!held) {
      invoke.reject(TranscriptionErrors.BUSY)
      return
    }
    val intent = Intent(activity, TranscriptionService::class.java)
      .setAction(TranscriptionService.ACTION_START)
      .putExtra(TranscriptionService.EXTRA_ITEM_ID, itemId)
      .putExtra(TranscriptionService.EXTRA_AUDIO_PATH, file.absolutePath)
      .putExtra(TranscriptionService.EXTRA_DIARIZE, diarize)
      .putExtra(TranscriptionService.EXTRA_LANG, readAppLang(invoke))
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        activity.startForegroundService(intent)
      } else {
        activity.startService(intent)
      }
    } catch (e: Exception) {
      Logger.error("transcribeInterview failed: ${e.message}")
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      invoke.reject(TranscriptionErrors.INTERNAL)
      return
    } catch (_: Throwable) {
      try {
        TranscriptionController.releaseReservation()
      } catch (_: Throwable) {
      }
      invoke.reject(TranscriptionErrors.INTERNAL)
      return
    }
    val ret = JSObject()
    ret.put("started", true)
    ret.put("state", TranscriptionController.STATE_RUNNING)
    invoke.resolve(ret)
  }

  @Command
  fun transcriptionStatus(invoke: Invoke) {
    try {
      val filter = try {
        invoke.getArgs().getString("itemId", null)?.takeIf { it.isNotBlank() }
      } catch (_: Exception) {
        null
      }
      val snap = TranscriptionController.snapshot()
      val ret = JSObject()
      // A status filtered by another item never leaks this job: the
      // service runs one job at a time, so anything else reads idle.
      if (filter != null && snap.itemId != null && snap.itemId != filter) {
        ret.put("state", TranscriptionController.STATE_IDLE)
        ret.put("progress", 0)
        invoke.resolve(ret)
        return
      }
      ret.put("state", snap.state)
      if (snap.itemId != null) ret.put("itemId", snap.itemId)
      ret.put("progress", snap.progress)
      if (snap.phase != null) ret.put("phase", snap.phase)
      val result = snap.result
      if (result != null) ret.put("result", transcriptionResultJson(result))
      if (snap.errorCode != null) ret.put("error", snap.errorCode)
      if (snap.missingModelIds.isNotEmpty()) {
        val missing = JSArray()
        for (id in snap.missingModelIds) missing.put(id)
        ret.put("missingModelIds", missing)
      }
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("transcriptionStatus failed: ${e.message}")
      invoke.reject(TranscriptionErrors.INTERNAL)
    }
  }

  @Command
  fun cancelTranscription(invoke: Invoke) {
    try {
      TranscriptionController.requestCancel()
    } catch (_: Exception) {
    }
    invoke.resolve()
  }

  private fun transcriptionResultJson(result: TranscriptionResult): JSObject {
    val ret = JSObject()
    val segments = JSArray()
    for (seg in result.segments) {
      val entry = JSObject()
      entry.put("startMs", seg.startMs)
      entry.put("endMs", seg.endMs)
      entry.put("text", seg.text)
      if (seg.speaker != null) entry.put("speaker", seg.speaker)
      segments.put(entry)
    }
    ret.put("segments", segments)
    val models = JSArray()
    for (m in result.models) {
      val entry = JSObject()
      entry.put("modelId", m.id)
      entry.put("modelVersion", m.version)
      entry.put("modelSha256", m.sha256)
      models.put(entry)
    }
    ret.put("models", models)
    ret.put("diarized", result.diarized)
    return ret
  }

  /**
   * T53 S4/S7 installs one picked URI against its candidate catalog
   * files: a single candidate installs by stream; a shared HF name
   * (e.g. `inference.onnx` backing det AND rec) is disambiguated by
   * content (size AND sha256) and installs the match; bytes matching
   * no candidate read `ChecksumMismatch`, an unreadable stream reads
   * `Failed`. Never throws.
   */
  private fun installPickedFile(
    spec: app.tauri.capture.ml.ModelSpec,
    candidates: List<app.tauri.capture.ml.ModelFile>,
    uri: android.net.Uri
  ): app.tauri.capture.ml.DownloadResult {
    try {
      if (candidates.size == 1) {
        val stream = try {
          activity.contentResolver.openInputStream(uri)
        } catch (_: OutOfMemoryError) {
          return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
        } catch (_: Exception) {
          null
        } ?: return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_READ_FILE)
        return try {
          stream.use { modelStore.installFromStream(spec.id, candidates.single().name, it) }
        } catch (_: OutOfMemoryError) {
          Logger.error("installPickedFile OOM")
          app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
        } catch (e: Exception) {
          Logger.error("installPickedFile failed: ${e.message}")
          app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
        }
      }
      // R1-001: bound the ambiguous-name read by the largest pinned
      // candidate size; anything larger cannot match and reads
      // `ChecksumMismatch` without ever holding the whole document.
      // Every OutOfMemoryError reads `Failed`, never a process death.
      val maxBytes = candidates.maxOf { it.bytes }
      val pickedStream = try {
        activity.contentResolver.openInputStream(uri)
      } catch (_: OutOfMemoryError) {
        return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
      } catch (_: Exception) {
        null
      } ?: return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_READ_FILE)
      val bytes = try {
        pickedStream.use { readBoundedBytes(it, maxBytes) }
      } catch (_: OutOfMemoryError) {
        return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
      } catch (_: Exception) {
        return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_READ_FILE)
      } ?: return app.tauri.capture.ml.DownloadResult.ChecksumMismatch
      val match = matchCandidateByBytes(candidates, bytes)
        ?: return app.tauri.capture.ml.DownloadResult.ChecksumMismatch
      return try {
        bytes.inputStream().use { modelStore.installFromStream(spec.id, match.name, it) }
      } catch (_: OutOfMemoryError) {
        Logger.error("installPickedFile OOM")
        app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
      } catch (e: Exception) {
        Logger.error("installPickedFile failed: ${e.message}")
        app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
      }
    } catch (_: OutOfMemoryError) {
      Logger.error("installPickedFile OOM")
      return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
    } catch (e: Exception) {
      Logger.error("installPickedFile failed: ${e.message}")
      return app.tauri.capture.ml.DownloadResult.Failed(MODEL_ERR_INSTALL)
    }
  }

  /** T53 S4/S7 every URI the picker returned (multi selection first,
   * then a lone pick). Never throws. */
  private fun collectPickerUris(result: ActivityResult): List<android.net.Uri> {
    val out = mutableListOf<android.net.Uri>()
    try {
      val clip = result.data?.clipData
      if (clip != null) {
        for (i in 0 until clip.itemCount) {
          try {
            clip.getItemAt(i)?.uri?.let { if (!out.contains(it)) out.add(it) }
          } catch (_: Exception) {
          }
        }
      }
      try {
        result.data?.data?.let { if (!out.contains(it)) out.add(it) }
      } catch (_: Exception) {
      }
    } catch (_: Exception) {
    }
    return out
  }

  /** T53 S4/S7 SAF display name of one picked URI (null when unknown). */
  private fun pickerDisplayName(uri: android.net.Uri): String? {
    return try {
      activity.contentResolver.query(
        uri,
        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null
      )?.use { cursor ->
        if (!cursor.moveToFirst()) return null
        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
        if (idx < 0) return null
        cursor.getString(idx)?.takeIf { !it.isNullOrEmpty() }
      }
    } catch (_: Exception) {
      null
    }
  }

  @Command
  fun modelsUsage(invoke: Invoke) {
    try {
      val ret = JSObject()
      ret.put("bytes", modelStore.usageBytes())
      invoke.resolve(ret)
    } catch (e: Exception) {
      Logger.error("modelsUsage failed: ${e.message}")
      invoke.reject(MODEL_ERR_USAGE)
    }
  }

  companion object {
    /**
     * T58 S4/S8: the single shared UVDoc gate (one dewarp at a time,
     * L127). Every `flattenDerived` run — manual and background auto
     * alike — holds this permit, so concurrent `edit_photo` threads
     * queue instead of overlapping their inferences and output
     * bitmaps. Companion-wide so all plugin instances share it.
     */
    val dewarpGate = app.tauri.capture.ml.DewarpGate()
    /** R9 field-diagnosis logcat tag: every auto-correct decision lands here. */
    const val AUTO_CORRECT_TAG = "EntropiaAutoCorrect"
    /**
     * T30-B S5: release-visible INFO tag for the flatten timing
     * (`EntropiaDewarp ms=<total> infer=<ms> w=<w> h=<h>`, no paths).
     */
    const val DEWARP_TAG = "EntropiaDewarp"

    /**
     * T53 S4/S7 pure outcome of the multi-file picker install: any
     * picked file rejected for wrong bytes reads `checksumMismatch`,
     * even when every catalog file is already on disk (a rejection is
     * never a clean `installed`); otherwise every catalog file present
     * and verified reads `installed`; a verified subset with no errors
     * reads `partial` (resumable); any other failure reads `failed`.
     * Pure and JVM-tested (`InstallFilesStatusTest`).
     */
    @JvmStatic
    fun installFilesStatus(allInstalled: Boolean, hadMismatch: Boolean, hadFailure: Boolean): String =
      when {
        hadMismatch -> "checksumMismatch"
        allInstalled -> "installed"
        hadFailure -> "failed"
        else -> "partial"
      }

    /**
     * R1-001 T53 S4 bounded read of one picked document for the
     * ambiguous-name picker path: at most [maxBytes] bytes are kept
     * and at most one extra chunk is consumed; null reads over the
     * bound (the caller reports `checksumMismatch`: the catalog pins
     * `bytes` per file, so anything larger cannot match). Chunked, so
     * a large local file or hostile provider cannot force an unbounded
     * allocation. Pure and JVM-tested (`InstallPickerReadTest`).
     */
    @JvmStatic
    fun readBoundedBytes(input: java.io.InputStream, maxBytes: Long): ByteArray? {
      if (maxBytes < 0) return null
      val out = java.io.ByteArrayOutputStream()
      val buf = ByteArray(8192)
      var total = 0L
      while (true) {
        val read = input.read(buf)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        out.write(buf, 0, read)
      }
      return out.toByteArray()
    }

    /**
     * T53 S4/S7 disambiguates a shared HF file name (e.g.
     * `inference.onnx` backing det AND rec) by content: the single
     * candidate whose size AND sha256 match [bytes], else null (the
     * caller reports `checksumMismatch`). Pure and JVM-tested.
     */
    @JvmStatic
    fun matchCandidateByBytes(
      candidates: List<app.tauri.capture.ml.ModelFile>,
      bytes: ByteArray
    ): app.tauri.capture.ml.ModelFile? {
      if (bytes.isEmpty()) return null
      val sha = try {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.digest(bytes).joinToString("") { "%02x".format(it) }
      } catch (_: Exception) {
        return null
      }
      return candidates.firstOrNull { it.bytes == bytes.size.toLong() && it.sha256 == sha }
    }

    /**
     * T40 S6: release-visible INFO tag for the recognition timing
     * (`EntropiaOcr model=<id> ms=<total> det=<det> rec=<rec>` +
     * ` lines=<n> w=<w> h=<h>`, no paths).
     */
    const val OCR_TAG = "EntropiaOcr"

    /**
     * T40 S6: one logcat line per recognition run (model id, total ms,
     * detection ms, recognition ms, line count, image size; no paths).
     * Pure and JVM-tested, like the dewarp line.
     *
     * T50 S6: carries the model id that ran (`ocr` | `ocr-fast`), so
     * the S22 log tells manual (full) and automatic (fast) runs apart.
     *
     * T52 S4: a truncated page (45 s budget cut or 300-box cap)
     * appends ` truncated=1`, only when true.
     */
    fun ocrLogLine(modelId: String, totalMs: Long, detMs: Long, recMs: Long, lines: Int, w: Int, h: Int, truncated: Boolean = false): String =
      "model=$modelId ms=$totalMs det=$detMs rec=$recMs lines=$lines w=$w h=$h" + if (truncated) " truncated=1" else ""

    /** T40 S6/S7 user-facing recognition errors (es, mirrored by the UI). */
    const val OCR_ERR_NOT_INSTALLED = "El modelo de reconocimiento de texto no está instalado"
    const val OCR_ERR_FAILED = "No se pudo reconocer el texto"

    /**
     * T36 S8: one logcat line per UVDoc flatten run (total ms plus
     * inference ms, same `Entropia*` tag convention as the other
     * models). Pure and JVM-tested: both `flattenDerived` branches
     * (grid and legacy weights) share it.
     */
    fun dewarpLogLine(totalMs: Long, inferMs: Long, w: Int, h: Int): String =
      "ms=$totalMs infer=$inferMs w=$w h=$h"

    /**
     * R2-009/R2-010 user-facing model errors: single source for the
     * literals shared by `readableDownloadFailure` and every model
     * command reject. Mirrored by the `KOTLIN_MODEL_ERRORS` fixture in
     * `apps/mobile/src/lib/errors.test.ts` — rename on both sides, and
     * keep them exact: the TS `KNOWN` map keys on the raw text.
     */
    const val MODEL_ERR_NOT_FOUND = "No se encontró el modelo"
    const val MODEL_ERR_BUSY = "Ya hay una descarga en curso para este modelo"
    const val MODEL_ERR_DOWNLOAD = "No se pudo descargar el modelo"
    const val MODEL_ERR_LIST = "No se pudo listar los modelos"
    const val MODEL_ERR_USAGE = "No se pudo medir el espacio usado"
    const val MODEL_ERR_DELETE = "No se pudo borrar el modelo"
    const val MODEL_ERR_INSTALL = "No se pudo instalar el modelo"
    const val MODEL_ERR_CANCELLED = "Instalación cancelada"
    const val MODEL_ERR_READ_FILE = "No se pudo leer el archivo elegido"
    const val MODEL_ERR_NO_PICKER = "No hay selector de archivos disponible"
    const val MODEL_ERR_MULTI_FILE = "Este modelo necesita varios archivos"
    /**
     * R1: the new weights verified (size+sha) but do not load — the
     * previous revision stays active. Mirrored in `errors.ts` (es+en)
     * and pinned by `KOTLIN_MODEL_ERRORS` in `errors.test.ts`.
     */
    const val MODEL_ERR_MODEL_LOAD = "El nuevo modelo no se pudo cargar; se mantiene la versión anterior"

    const val DEWARP_ERR_MODEL_NOT_INSTALLED = "El modelo de aplanado no está instalado"
    const val DEWARP_ERR_NEEDS_ADVANCED = "El aplanado necesita el modo Avanzada"
    const val DEWARP_ERR_FAILED = "No se pudo aplanar la página"

    /**
     * T12 R3-02 picks the dewarp-unavailable reject: anything but
     * Advanced mode reads as the mode gate (even with the model
     * installed); Advanced without the model/runtime reads as the
     * missing model. Pure (JVM-testable) so the editor and the tests
     * share the gate order.
     */
    @JvmStatic
    fun dewarpUnavailableError(modeRaw: String?): String {
      return if (NeuralSettings.normalizeMode(modeRaw) != NeuralSettings.MODE_ADVANCED) DEWARP_ERR_NEEDS_ADVANCED
      else DEWARP_ERR_MODEL_NOT_INSTALLED
    }

    /**
     * JD-A-008: replaces [dest] with the bytes [write] produces only
     * when it reports success: the bytes go to a hidden temp file in
     * the same directory (synced) and are renamed over [dest]
     * atomically. On false, an exception (e.g. a full disk), a failed
     * sync or close, or OOM the existing [dest] (the geometric
     * fallback) is untouched and the temp file is removed. [open] and
     * [sync] are test seams.
     */
    fun writeReplacing(
      dest: File,
      open: (File) -> java.io.FileOutputStream = { java.io.FileOutputStream(it) },
      sync: (java.io.FileOutputStream) -> Unit = { it.fd.sync() },
      write: (java.io.OutputStream) -> Boolean,
    ): Boolean {
      val dir = dest.absoluteFile.parentFile ?: return false
      val tmp = File(dir, ".${dest.name}.flat.tmp")
      var renamed = false
      return try {
        // A sync or close failure propagates (use rethrows a close
        // failure after a clean block) and counts as a failed write.
        val ok = open(tmp).use { stream ->
          val written = write(stream)
          if (written) {
            stream.flush()
            sync(stream)
          }
          written
        }
        if (!ok) return false
        renamed = tmp.renameTo(dest)
        renamed
      } catch (_: Exception) {
        false
      } catch (_: OutOfMemoryError) {
        false
      } finally {
        if (!renamed) {
          try {
            tmp.delete()
          } catch (_: Exception) {
          }
        }
      }
    }

    /**
     * R8 file names the share/save export commands accept: only our own
     * export zips (the EntropIA package and the readable PC zip), never a
     * path. The `..` check runs before the suffix check so `x..pc.zip`
     * cannot sneak through as a suffix match.
     */
    @JvmStatic
    fun isExportFileName(arg: String?): Boolean {
      if (arg.isNullOrEmpty()) return false
      if (arg.contains('/') || arg.contains('\\') || arg.contains("..")) return false
      return arg.endsWith(".entropia.zip") || arg.endsWith(".pc.zip")
    }
  }
}
