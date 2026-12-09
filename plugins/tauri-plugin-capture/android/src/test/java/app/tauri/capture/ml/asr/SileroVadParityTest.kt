package app.tauri.capture.ml.asr

import app.tauri.capture.ml.OnnxEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * T1 S4/S8: Silero VAD parity against the desktop bench (gated: needs
 * `ENTROPIA_ASR_MODELS`, e.g. `/tmp/entropia-ml/asr/models`, for
 * layout discovery; the VAD weights come from `ENTROPIA_VAD_MODEL`
 * (file or dir) or the sibling `/tmp/entropia-ml/models/silero-vad-v5`
 * checkout the task points at).
 *
 * Feeds the 3 silence probes (expect zero segments: with the bench
 * VAD gate every model scores 0/3) and the 2 long-form clips in
 * 1 s streaming chunks, then post-processes exactly like
 * `vad_segment.py` and compares against the desktop sherpa segments
 * (`results/vad_segments` JSONs, 24 and 27 segments): counts close
 * to the bench and total speech within 5 %.
 */
class SileroVadParityTest {

  private data class Layout(
    val vadFile: File,
    val vadSha: String,
    val silence: List<File>,
    val clips: List<Pair<File, List<Pair<Double, Double>>>>
  )

  private fun layout(): Layout? {
    val base = (System.getenv("ENTROPIA_ASR_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ASR_MODELS", base.isNotBlank())
    val asr = File(File(base).parentFile?.parent ?: "", "asr")
    val vadFile = run {
      val explicit = (System.getenv("ENTROPIA_VAD_MODEL") ?: "").trim()
      if (explicit.isNotBlank()) {
        val f = File(explicit)
        if (f.isFile) return@run f
        val nested = File(f, SileroVad.FILE_NAME)
        if (nested.isFile) return@run nested
      }
      val sibling = File(File(base).parentFile?.parent ?: "", "models/silero-vad-v5/${SileroVad.FILE_NAME}")
      if (sibling.isFile) return@run sibling
      File("")
    }
    Assume.assumeTrue("needs VAD weights (ENTROPIA_VAD_MODEL or /tmp/entropia-ml/models/silero-vad-v5)", vadFile.isFile)
    val sha = AsrOrt.sha256Hex(vadFile)
    Assume.assumeTrue("unreadable $vadFile", sha != null)
    val silenceDir = File(asr, "data/silence")
    Assume.assumeTrue("missing $silenceDir", silenceDir.isDirectory)
    val silence = silenceDir.listFiles { f -> f.name.endsWith(".wav") }!!.sortedBy { it.name }
    Assume.assumeTrue("expected 3 silence probes", silence.size == 3)
    val clips = listOf("clip_00", "clip_01").map { clip ->
      val wav = File(asr, "data/longform/$clip.wav")
      val seg = File(asr, "results/vad_segments/$clip.json")
      Assume.assumeTrue("missing $wav / $seg", wav.isFile && seg.isFile)
      wav to readSegs(seg)
    }
    return Layout(vadFile, sha!!, silence, clips)
  }

  private fun vad(layout: Layout): SileroVad {
    return when (val l = SileroVad.load(layout.vadFile, layout.vadSha)) {
      is OnnxEngine.Outcome.Ok -> l.value
      is OnnxEngine.Outcome.Err -> throw AssertionError(l.failure.reason)
    }
  }

  @Test
  fun `silence probes produce no segments`() {
    val l = layout() ?: return
    val vad = vad(l)
    try {
      for (wav in l.silence) {
        vad.reset()
        val raw = mutableListOf<SileroVad.RawSegment>()
        for (chunk in chunks(readMono16(wav), 16000)) {
          val out = vad.accept(chunk)
          assertTrue("$wav: expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
          raw += (out as OnnxEngine.Outcome.Ok).value
        }
        raw += vad.flush()
        val timed = SileroVad.postProcess(raw)
        assertTrue("${wav.name}: expected no segments, got $timed", timed.isEmpty())
      }
    } finally {
      vad.close()
      AsrOrt.releaseAll()
    }
  }

  @Test
  fun `long-form segment counts stay close to the bench`() {
    val l = layout() ?: return
    val vad = vad(l)
    try {
      for ((wav, bench) in l.clips) {
        vad.reset()
        val raw = mutableListOf<SileroVad.RawSegment>()
        for (chunk in chunks(readMono16(wav), 16000)) {
          val out = vad.accept(chunk)
          assertTrue("${wav.name}: expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
          raw += (out as OnnxEngine.Outcome.Ok).value
        }
        raw += vad.flush()
        val timed = SileroVad.postProcess(raw)
        val benchSpeech = bench.sumOf { it.second - it.first }
        val ourSpeech = timed.sumOf { it.endS - it.startS }
        println(
          "SileroVadParityTest: ${wav.nameWithoutExtension} ours=${timed.size} " +
            "bench=${bench.size} speech=${"%.1f".format(ourSpeech)}s bench=${"%.1f".format(benchSpeech)}s"
        )
        assertTrue(
          "${wav.name}: ${timed.size} segments, bench has ${bench.size}",
          Math.abs(timed.size - bench.size) <= 2
        )
        assertTrue(
          "${wav.name}: speech ${ourSpeech}s vs bench ${benchSpeech}s",
          Math.abs(ourSpeech - benchSpeech) <= 0.05 * benchSpeech
        )
      }
    } finally {
      vad.close()
      AsrOrt.releaseAll()
    }
  }

  // ---- helpers ----

  private fun chunks(pcm: FloatArray, size: Int): List<FloatArray> {
    val out = mutableListOf<FloatArray>()
    var off = 0
    while (off < pcm.size) {
      val end = minOf(off + size, pcm.size)
      out.add(pcm.copyOfRange(off, end))
      off = end
    }
    return out
  }

  private fun readSegs(file: File): List<Pair<Double, Double>> {
    val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(file.readText())
      .map { it.value.toDouble() }.toList()
    assertTrue("odd floats in $file", nums.size % 2 == 0)
    return nums.chunked(2).map { it[0] to it[1] }
  }

  private fun readMono16(wav: File): FloatArray {
    val bytes = wav.readBytes()
    assertTrue("not RIFF", bytes.size > 44 && bytes[0] == 'R'.code.toByte() && bytes[8] == 'W'.code.toByte())
    var pos = 12
    var dataOff = -1
    var dataLen = 0
    while (pos + 8 <= bytes.size) {
      val size = ((bytes[pos + 4].toInt() and 0xFF)) or
        ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
        ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      val tag = String(bytes, pos, 4, Charsets.US_ASCII)
      if (tag == "data") {
        dataOff = pos + 8
        dataLen = size
        break
      }
      pos += 8 + size + (size and 1)
    }
    assertTrue("no data chunk in $wav", dataOff >= 0)
    val n = minOf(dataLen, bytes.size - dataOff) / 2
    return FloatArray(n) { i ->
      val lo = bytes[dataOff + 2 * i].toInt() and 0xFF
      val hi = bytes[dataOff + 2 * i + 1].toInt()
      ((hi shl 8) or lo).toShort().toFloat() / 32768f
    }
  }
}
