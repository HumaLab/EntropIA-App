package app.tauri.capture.transcribe

import java.io.File

/**
 * D5: canonical-path confinement for transcribable interview audio.
 * Pure (JVM-testable, no Activity): only a `.aac` file directly inside
 * `<filesDir>/recordings` resolves; sidecar `.segment.aac` files and
 * anything outside (absolute, traversal, symlink escape) read null.
 */
fun resolveTranscribableAudio(filesDir: File, arg: String): File? {
  return try {
    if (arg.isEmpty()) return null
    val recordings = File(filesDir, "recordings")
    val base = recordings.canonicalPath
    val candidate = if (File(arg).isAbsolute) File(arg) else File(recordings, arg)
    val canonical = candidate.canonicalPath
    if (!canonical.startsWith(base + File.separator)) return null
    if (!canonical.endsWith(".aac") || canonical.endsWith(".segment.aac")) return null
    File(canonical)
  } catch (_: Exception) {
    null
  }
}

/**
 * D5: modest item-id validation (the store key, never a path).
 * 1..128 chars of letters, digits, `-`/`_` only.
 */
fun isValidTranscriptionItemId(id: String): Boolean {
  if (id.isEmpty() || id.length > 128) return false
  for (c in id) {
    if (!(c.isLetterOrDigit() || c == '-' || c == '_')) return false
  }
  return true
}

/**
 * D3/D4: pure stop decision for the service. Stops only while still
 * owning the service (`stillOwner`: this job's startId is still the
 * service's) and the controller is idle (no running or reserved job).
 */
fun shouldStopAfterJob(controllerBusy: Boolean, stillOwner: Boolean): Boolean =
  stillOwner && !controllerBusy

/**
 * D5: sweeps `transcription-*.pcm32f` temp files left by a process
 * kill (~230 MB/h). Deletes entries older than [jobStartMs]; returns
 * the deleted count. Never throws. Pure apart from the clock the
 * caller passes in (testable).
 */
fun sweepStaleTranscriptionCache(cacheDir: File, jobStartMs: Long): Int {
  return try {
    if (!cacheDir.isDirectory) return 0
    var deleted = 0
    val files = try {
      cacheDir.listFiles()
    } catch (_: Exception) {
      null
    } ?: return 0
    for (f in files) {
      try {
        val name = f.name
        if (!name.startsWith("transcription-") || !name.endsWith(".pcm32f")) continue
        if (!f.isFile) continue
        val mtime = try {
          f.lastModified()
        } catch (_: Exception) {
          0L
        }
        if (mtime >= jobStartMs) continue
        if (f.delete()) deleted++
      } catch (_: Exception) {
      }
    }
    deleted
  } catch (_: Exception) {
    0
  }
}
