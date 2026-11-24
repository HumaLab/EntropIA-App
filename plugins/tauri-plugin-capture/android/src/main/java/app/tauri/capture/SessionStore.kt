package app.tauri.capture

import app.tauri.Logger
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persistent recording session: a small JSON sidecar next to the audio file
 * (`<name>.session.json`) that survives an app kill.
 *
 * Written when a recording starts and refreshed on pause/resume/stop and
 * roughly every 10 s while recording. A clean stop marks it `finished`, so
 * any sidecar that is not finished while no service is running means the
 * recording was interrupted and must go through ADTS recovery.
 */
internal data class RecordingMarker(val ms: Long, val label: String)

internal data class RecordingSession(
  val path: String,
  val startedAt: Long,
  val state: String,
  val elapsedMs: Long,
  val durationMs: Long = 0L,
  val discardedBytes: Long = 0L,
  val frames: Int = 0,
  val markers: List<RecordingMarker> = emptyList(),
  val resumeSegment: String? = null,
  /**
   * T6 S5b M1 session interruption marks (audio-timeline ms). The UI adds
   * any missing store markers from this list on mount, restart and after
   * the stop; joined-timeline ms on finished sessions.
   */
  val interruptions: List<Long> = emptyList()
)

internal object SessionStore {
  const val STATE_RECORDING = "recording"
  const val STATE_PAUSED = "paused"
  const val STATE_INTERRUPTED = "interrupted"
  const val STATE_FINISHED = "finished"

  fun sidecarFor(outputPath: String): File = File("$outputPath.session.json")

  fun write(session: RecordingSession) {
    try {
      val json = JSONObject()
      json.put("path", session.path)
      json.put("started_at", session.startedAt)
      json.put("state", session.state)
      json.put("elapsed_ms", session.elapsedMs)
      json.put("duration_ms", session.durationMs)
      json.put("discarded_bytes", session.discardedBytes)
      json.put("frames", session.frames)
      val markers = JSONArray()
      for (marker in session.markers) {
        val entry = JSONObject()
        entry.put("ms", marker.ms)
        entry.put("label", marker.label)
        markers.put(entry)
      }
      json.put("markers", markers)
      if (session.resumeSegment != null) json.put("resume_segment", session.resumeSegment)
      if (session.interruptions.isNotEmpty()) {
        val marks = JSONArray()
        for (mark in session.interruptions) marks.put(mark)
        json.put("interruptions", marks)
      }
      sidecarFor(session.path).writeText(json.toString())
    } catch (e: Exception) {
      Logger.error("Could not write recording session: ${e.message}")
    }
  }

  fun read(outputPath: String): RecordingSession? {
    return try {
      val file = sidecarFor(outputPath)
      if (!file.exists()) return null
      fromJson(JSONObject(file.readText()), outputPath)
    } catch (e: Exception) {
      Logger.error("Could not read recording session: ${e.message}")
      null
    }
  }

  fun readSidecarFile(sidecar: File): RecordingSession? {
    return try {
      fromJson(JSONObject(sidecar.readText()), null)
    } catch (e: Exception) {
      Logger.error("Could not read recording session: ${e.message}")
      null
    }
  }

  private fun fromJson(json: JSONObject, fallbackPath: String?): RecordingSession? {
    val path = json.optString("path", fallbackPath ?: "")
    if (path.isEmpty()) return null
    val markers = mutableListOf<RecordingMarker>()
    val rawMarkers = json.optJSONArray("markers")
    if (rawMarkers != null) {
      for (i in 0 until rawMarkers.length()) {
        val entry = rawMarkers.optJSONObject(i) ?: continue
        markers.add(RecordingMarker(entry.optLong("ms", 0L), entry.optString("label", "")))
      }
    }
    val interruptions = mutableListOf<Long>()
    val rawInterruptions = json.optJSONArray("interruptions")
    if (rawInterruptions != null) {
      for (i in 0 until rawInterruptions.length()) {
        interruptions.add(rawInterruptions.optLong(i, -1L).takeIf { it >= 0L } ?: continue)
      }
    }
    val resumeSegment = json.optString("resume_segment", "")
    return RecordingSession(
      path = path,
      startedAt = json.optLong("started_at", 0L),
      state = json.optString("state", STATE_INTERRUPTED),
      elapsedMs = json.optLong("elapsed_ms", 0L),
      durationMs = json.optLong("duration_ms", 0L),
      discardedBytes = json.optLong("discarded_bytes", 0L),
      frames = json.optInt("frames", 0),
      markers = markers,
      resumeSegment = if (resumeSegment.isNullOrEmpty()) null else resumeSegment,
      interruptions = interruptions
    )
  }

  fun delete(outputPath: String) {
    try {
      sidecarFor(outputPath).delete()
    } catch (e: Exception) {
      Logger.error("Could not delete recording session: ${e.message}")
    }
  }

  fun listSidecars(dir: File): List<File> {
    return try {
      dir.listFiles { file -> file.isFile && file.name.endsWith(".session.json") }
        ?.toList().orEmpty()
    } catch (_: Exception) {
      emptyList()
    }
  }
}
