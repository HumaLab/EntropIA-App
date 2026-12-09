package app.tauri.capture.ml.diar

import app.tauri.capture.ml.OnnxEngine
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 S4/S8: gated parity of the Kotlin diarizer against the desktop
 * bench. Runs only when `ENTROPIA_ASR_MODELS` (or
 * `entropia.asrModels`) points at `/tmp/entropia-ml/asr/models`;
 * otherwise it prints the skip and passes, so offline suites stay
 * green. Never touches a phone: everything runs on the JVM with the
 * desktop ORT jar.
 *
 * On >=4 bench interviews (the shortest eval files, to bound the
 * runtime): the Kotlin RTTM must match the sherpa hypotheses in
 * `diar-results/hyp/wes_auto` (pyannote 3.0 + WeSpeaker, threshold
 * 0.65) with DER <= 0.02 at collar 0.25, and its DER vs the reference
 * must stay within +-0.02 of the sherpa hypothesis on the same file.
 */
class SpeakerDiarizerParityTest {

  private val allFiles = listOf("iv05", "iv06", "iv09", "iv10")

  /** Subset to run: `ENTROPIA_DIAR_FILES` (or `entropia.diarFiles`), comma-separated; default all. */
  private fun selectedFiles(): List<String> {
    val prop = try {
      System.getProperty("entropia.diarFiles", "")
    } catch (_: Exception) {
      ""
    }.trim()
    val raw = (if (prop.isNotEmpty()) prop else (System.getenv("ENTROPIA_DIAR_FILES") ?: "")).trim()
    if (raw.isEmpty()) return allFiles
    val want = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    return allFiles.filter { it in want }
  }

  private data class Layout(
    val segModel: File,
    val embModel: File,
    val interviews: File,
    val hypDir: File
  )

  private fun locate(): Layout? {
    val prop = try {
      System.getProperty("entropia.asrModels", "")
    } catch (_: Exception) {
      ""
    }.trim()
    val env = (System.getenv("ENTROPIA_ASR_MODELS") ?: "").trim()
    val dir = File(if (prop.isNotEmpty()) prop else env)
    if ((if (prop.isNotEmpty()) prop else env).isEmpty() || !dir.isDirectory) {
      println("SpeakerDiarizerParityTest: skipped (ENTROPIA_ASR_MODELS not set)")
      return null
    }
    val seg = File(dir, "sherpa-onnx-pyannote-segmentation-3-0/model.onnx")
    val emb = File(dir, "wespeaker_en_voxceleb_resnet34.onnx")
    val root = dir.parentFile ?: dir
    val out = Layout(seg, emb, File(root, "interviews"), File(root, "diar-results/hyp/wes_auto"))
    if (!seg.isFile || !emb.isFile || !out.interviews.isDirectory || !out.hypDir.isDirectory) {
      println("SpeakerDiarizerParityTest: skipped (models/interviews/hypotheses not under $dir)")
      return null
    }
    return out
  }

  private fun sha256Hex(f: File): String {
    val d = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { ins ->
      val buf = ByteArray(1 shl 16)
      while (true) {
        val n = ins.read(buf)
        if (n <= 0) break
        d.update(buf, 0, n)
      }
    }
    return d.digest().joinToString("") { "%02x".format(it) }
  }

  /** Minimal 16-bit PCM mono WAV reader (the bench mixes are that format). */
  private fun readMono16(wav: File): FloatArray {
    val raw = wav.readBytes()
    fun u16(at: Int) = (raw[at].toInt() and 0xff) or ((raw[at + 1].toInt() and 0xff) shl 8)
    fun u32(at: Int) = (u16(at) or (u16(at + 2) shl 16))
    require(raw.size > 44 && raw[0] == 'R'.code.toByte() && u16(20) == 1 && u16(22) == 1) {
      "not 16-bit mono PCM: $wav"
    }
    require(u32(24) == 16000 && u16(34) == 16) { "not 16 kHz 16-bit: $wav" }
    var at = 12
    var dataAt = -1
    var dataLen = 0
    while (at + 8 <= raw.size) {
      val id = String(byteArrayOf(raw[at], raw[at + 1], raw[at + 2], raw[at + 3]), Charsets.US_ASCII)
      val len = u32(at + 4)
      if (id == "data") {
        dataAt = at + 8
        dataLen = len
        break
      }
      at += 8 + len
    }
    require(dataAt >= 0) { "no data chunk: $wav" }
    val n = minOf(dataLen, raw.size - dataAt) / 2
    return FloatArray(n) { i ->
      val v = (raw[dataAt + 2 * i].toInt() and 0xff) or ((raw[dataAt + 2 * i + 1].toInt()) shl 8)
      (v.toShort().toInt() / 32768.0).toFloat()
    }
  }

  private fun readRttm(f: File): List<Triple<Double, Double, String>> {
    return f.readLines().mapNotNull { line ->
      val p = line.trim().split(Regex("\\s+"))
      if (p.size < 8 || p[0] != "SPEAKER") null
      else {
        val s = p[3].toDoubleOrNull() ?: return@mapNotNull null
        val d = p[4].toDoubleOrNull() ?: return@mapNotNull null
        Triple(s, s + d, p[7])
      }
    }
  }

  @Test
  fun `kotlin diarization matches sherpa hypotheses`() {
    val layout = locate() ?: return
    if (!OnnxEngine.isRuntimeAvailable()) {
      println("SpeakerDiarizerParityTest: skipped (no ORT runtime)")
      return
    }
    // The models must be the exact bench files (sizes + sha prefix
    // recorded in diar-results/results.json).
    assertEquals(5992913L, layout.segModel.length())
    assertEquals(26534404L, layout.embModel.length())
    val segSha = sha256Hex(layout.segModel)
    val embSha = sha256Hex(layout.embModel)
    println("SpeakerDiarizerParityTest: seg sha16=${segSha.substring(0, 16)} emb sha16=${embSha.substring(0, 16)}")
    assertTrue("segmentation model", segSha.startsWith("220ad67ca923bef2"))
    assertTrue("embedding model", embSha.startsWith("6928c40c3b5c6953"))

    val files = selectedFiles()
    if (files.isEmpty()) {
      println("SpeakerDiarizerParityTest: skipped (no matching files in ENTROPIA_DIAR_FILES)")
      return
    }
    var refSum = 0.0
    for (id in files) {
      val wav = File(layout.interviews, "$id/mix.wav")
      val ref = readRttm(File(layout.interviews, "$id/ref.rttm"))
      val sherpaHyp = readRttm(File(layout.hypDir, "$id.rttm"))
      assertTrue("missing $id", wav.isFile && ref.isNotEmpty() && sherpaHyp.isNotEmpty())

      val pcm = readMono16(wav)
      val src = object : PcmSource {
        override val lengthSamples: Int = pcm.size
        override fun read(offsetSamples: Int, count: Int): FloatArray {
          val end = minOf(pcm.size, offsetSamples + count)
          if (offsetSamples >= end) return FloatArray(0)
          return pcm.copyOfRange(offsetSamples, end)
        }
      }
      var progressCalls = 0
      val t0 = System.nanoTime()
      val out = SpeakerDiarizer.diarize(
        segModel = layout.segModel,
        segSha256 = segSha,
        embModel = layout.embModel,
        embSha256 = embSha,
        source = src,
        numSpeakers = null,
        threshold = 0.65f,
        onProgress = { _, _, _ -> progressCalls++ },
        isCancelled = null
      )
      val wallS = (System.nanoTime() - t0) / 1e9
      val segs = when (out) {
        is SpeakerDiarizer.Outcome.Ok -> out.value
        is SpeakerDiarizer.Outcome.Err -> throw AssertionError("$id: ${out.reason}")
      }
      println("SpeakerDiarizerParityTest: $id segments=${segs.size} progressCalls=$progressCalls wall=${"%.1f".format(wallS)}s rtf=${"%.2f".format(wallS / (pcm.size / 16000.0))}")
      assertTrue("$id: no progress reported", progressCalls > 0)

      val ours = segs.map { Triple(it.startMs / 1000.0, it.endMs / 1000.0, "S%02d".format(it.speaker)) }
      val vsSherpa = DiarDer.der(sherpaHyp, ours, 0.25).der
      val oursVsRef = DiarDer.der(ref, ours, 0.25).der
      val sherpaVsRef = DiarDer.der(ref, sherpaHyp, 0.25).der
      println(
        "SpeakerDiarizerParityTest: $id der25(ours,sherpa)=${"%.4f".format(vsSherpa)} " +
          "der25(ours,ref)=${"%.4f".format(oursVsRef)} der25(sherpa,ref)=${"%.4f".format(sherpaVsRef)}"
      )
      assertTrue("$id: der25(ours,sherpa)=$vsSherpa > 0.02", vsSherpa <= 0.02)
      val gap = Math.abs(oursVsRef - sherpaVsRef)
      assertTrue("$id: |der25(ours,ref)-der25(sherpa,ref)|=$gap > 0.02", gap <= 0.02)
      refSum += oursVsRef
    }
    println("SpeakerDiarizerParityTest: mean der25(ours,ref)=${"%.4f".format(refSum / files.size)} (bench wes_auto mean 0.2909)")
  }
}
