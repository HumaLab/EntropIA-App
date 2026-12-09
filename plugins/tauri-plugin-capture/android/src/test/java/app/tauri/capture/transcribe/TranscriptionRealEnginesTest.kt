package app.tauri.capture.transcribe

import app.tauri.capture.ml.ModelCatalog
import app.tauri.capture.ml.OnnxEngine
import app.tauri.capture.ml.asr.AsrOrt
import app.tauri.capture.ml.asr.MoonshineAsr
import app.tauri.capture.ml.asr.MoonshineTokenizer
import app.tauri.capture.ml.asr.SileroVad
import java.io.File
import java.text.Normalizer
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

/**
 * T5 S4/S8: gated end-to-end through the production [TranscriptionJob]
 * with REAL VAD + ASR engines (needs ENTROPIA_ASR_MODELS and the Silero
 * weights). Feeds PCM through the same interface the decoder adapter
 * uses — a fake decoder emitting 16 kHz float chunks in the exact
 * sizes/scale [app.tauri.capture.audio.Pcm16kDecoder] emits (1 s blocks
 * of [-1,1] floats) — on the long-form FLEURS clip and one interview.
 *
 * RED (before the R3-002 fix): 0 segments — the job discards the
 * RawSpeech spans from VadSession.accept and derives everything from
 * vad.finish (flush tail only), so all speech before the final flush
 * is silently dropped.
 */
class TranscriptionRealEnginesTest {

  private data class Engines(val vad: SileroVad, val asr: MoonshineAsr)

  private fun locateModels(): Triple<File, File, File>? {
    val base = (System.getenv("ENTROPIA_ASR_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ASR_MODELS", base.isNotBlank())
    val modelsDir = File(base)
    Assume.assumeTrue("missing $modelsDir", modelsDir.isDirectory)
    val vadFile = run {
      val explicit = (System.getenv("ENTROPIA_VAD_MODEL") ?: "").trim()
      if (explicit.isNotBlank()) {
        val f = File(explicit)
        if (f.isFile) return@run f
        val nested = File(f, SileroVad.FILE_NAME)
        if (nested.isFile) return@run nested
      }
      val sibling = File(modelsDir.parentFile?.parent ?: "", "models/silero-vad-v5/${SileroVad.FILE_NAME}")
      if (sibling.isFile) return@run sibling
      File("")
    }
    Assume.assumeTrue("needs VAD weights", vadFile.isFile)
    val asrDir = File(modelsDir, "moonshine-streaming-tiny-es")
    Assume.assumeTrue("missing $asrDir", File(asrDir, MoonshineAsr.FILE_DECODER).isFile)
    val asrRoot = File(modelsDir.parentFile?.parent ?: "", "asr")
    Assume.assumeTrue("cannot locate asr root", asrRoot.isDirectory)
    return Triple(vadFile, asrDir, asrRoot)
  }

  private fun loadEngines(vadFile: File, asrDir: File): Engines {
    val vadSpec = ModelCatalog.byId("vad-silero-v5")!!
    val vad = when (val o = SileroVad.load(vadFile, vadSpec.files.single().sha256)) {
      is OnnxEngine.Outcome.Ok -> o.value
      is OnnxEngine.Outcome.Err -> throw AssertionError("vad load: ${o.failure}")
    }
    val asrSpec = ModelCatalog.byId("asr-moonshine-tiny-es")!!
    val shas = asrSpec.files.associate { it.name to it.sha256 }
    val tok = when (val t = MoonshineTokenizer.load(File(asrDir, MoonshineAsr.FILE_TOKENIZER))) {
      is MoonshineTokenizer.Outcome.Ok -> t.value
      is MoonshineTokenizer.Outcome.Err -> throw AssertionError("tokenizer: $t")
    }
    val asr = when (val o = MoonshineAsr.load(asrDir, shas, tok)) {
      is OnnxEngine.Outcome.Ok -> o.value
      is OnnxEngine.Outcome.Err -> throw AssertionError("asr load: ${(o as OnnxEngine.Outcome.Err).failure}")
    }
    return Engines(vad, asr)
  }

  /** Fake decoder emitting exact Pcm16kDecoder chunk sizes/scale: 1 s [-1,1] float blocks. */
  private class PcmChunkDecoder(private val pcm: FloatArray) : TranscriptionDecoder {
    override fun decode(
      file: File,
      onChunk: (FloatArray) -> Unit,
      onProgress: (decodedMs: Long, totalMs: Long) -> Unit,
      isCancelled: () -> Boolean
    ) {
      val totalMs = (pcm.size * 1000L) / 16000L
      var off = 0
      var done = 0L
      while (off < pcm.size) {
        if (isCancelled()) throw TranscriptionCancelledException()
        val end = minOf(off + 16000, pcm.size)
        onChunk(pcm.copyOfRange(off, end))
        off = end
        done = (off * 1000L) / 16000L
        onProgress(done, totalMs)
      }
    }
  }

  private fun readMono16(wav: File): FloatArray {
    val bytes = wav.readBytes()
    assertTrue("not RIFF", bytes.size > 44)
    var pos = 12
    var dataOff = -1
    var dataLen = 0
    while (pos + 8 <= bytes.size) {
      val size = ((bytes[pos + 4].toInt() and 0xFF)) or
        ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
        ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      if (String(bytes, pos, 4, Charsets.US_ASCII) == "data") {
        dataOff = pos + 8
        dataLen = size
        break
      }
      pos += 8 + size + (size and 1)
    }
    assertTrue("no data in $wav", dataOff >= 0)
    val n = minOf(dataLen, bytes.size - dataOff) / 2
    return FloatArray(n) { i ->
      val lo = bytes[dataOff + 2 * i].toInt() and 0xFF
      val hi = bytes[dataOff + 2 * i + 1].toInt()
      ((hi shl 8) or lo).toShort().toFloat() / 32768f
    }
  }

  private fun normWords(s: String): List<String> {
    var t = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
    val sb = StringBuilder(t.length)
    for (c in t) sb.append(if (c.isLetterOrDigit() || c == ' ') c else ' ')
    return sb.toString().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
  }

  private fun wordEdits(ref: List<String>, hyp: List<String>): Int {
    var prev = IntArray(hyp.size + 1) { it }
    for (i in 1..ref.size) {
      val cur = IntArray(hyp.size + 1)
      cur[0] = i
      for (j in 1..hyp.size) {
        cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (ref[i - 1] == hyp[j - 1]) 0 else 1)
      }
      prev = cur
    }
    return prev[hyp.size]
  }

  @Test
  fun `real vad plus asr yields low-wer transcript on longform clip`() {
    val (vadFile, asrDir, asrRoot) = locateModels() ?: return
    if (!OnnxEngine.isRuntimeAvailable()) {
      println("TranscriptionRealEnginesTest: skipped (no ORT runtime)")
      return
    }
    val wav = File(asrRoot, "data/longform/clip_00.wav")
    val refFile = File(asrRoot, "data/longform/clip_00.txt")
    Assume.assumeTrue("missing $wav", wav.isFile)
    Assume.assumeTrue("missing $refFile", refFile.isFile)
    val engines = loadEngines(vadFile, asrDir)
    try {
      val pcm = readMono16(wav)
      val dir = createTempDir("treal")
      try {
        val job = TranscriptionJob(
          audioFile = File(dir, "in.aac").apply { writeText("fake") },
          cacheDir = dir,
          diarize = false,
          models = listOf(UsedModel("asr-moonshine-tiny-es", "8779ea4", "aa")),
          decoder = PcmChunkDecoder(pcm),
          vad = SileroVadSession(engines.vad),
          asr = MoonshineAsrRunner(engines.asr)
        )
        val out = job.run()
        assertTrue("expected Ok, got $out", out is TranscriptionOutcome.Ok)
        val segs = (out as TranscriptionOutcome.Ok).result.segments
        println("TranscriptionRealEnginesTest: clip_00 segments=${segs.size}")
        assertTrue("RED: expected speech segments on clip_00, got 0 (accept spans dropped?)", segs.isNotEmpty())
        val hyp = segs.joinToString(" ") { it.text }
        val refW = normWords(refFile.readText())
        val hypW = normWords(hyp)
        val wer = wordEdits(refW, hypW).toDouble() / refW.size.coerceAtLeast(1)
        println("TranscriptionRealEnginesTest: clip_00 WER=%.4f refWords=%d hypWords=%d".format(wer, refW.size, hypW.size))
        assertTrue("WER $wer > 0.15 on clip_00", wer <= 0.15)
      } finally {
        dir.deleteRecursively()
      }
    } finally {
      try { engines.vad.close() } catch (_: Exception) {}
      try { engines.asr.close() } catch (_: Exception) {}
      AsrOrt.releaseAll()
    }
  }

  @Test
  fun `real vad plus asr assigns speakers on interview when diarized`() {
    val (vadFile, asrDir, asrRoot) = locateModels() ?: return
    if (!OnnxEngine.isRuntimeAvailable()) {
      println("TranscriptionRealEnginesTest: skipped (no ORT runtime)")
      return
    }
    val wav = File(asrRoot, "interviews/iv05/mix.wav")
    Assume.assumeTrue("missing $wav", wav.isFile)
    val engines = loadEngines(vadFile, asrDir)
    try {
      val pcm = readMono16(wav)
      val dir = createTempDir("treal-diar")
      try {
        // Diarizer is faked (two turns) so this pins VAD+ASR segment
        // production plus the speaker-assignment rule without paying
        // the full diarization cost here.
        val turns = listOf(DiarTurn(0L, 160000L, 0), DiarTurn(160000L, 320000L, 1))
        val diar = object : DiarRunner {
          override fun diarize(
            source: PcmSourceRef,
            onProgress: (done: Int, total: Int) -> Unit,
            isCancelled: () -> Boolean
          ): DiarOutcome {
            onProgress(1, 1)
            return DiarOutcome.Ok(turns)
          }
        }
        val job = TranscriptionJob(
          audioFile = File(dir, "in.aac").apply { writeText("fake") },
          cacheDir = dir,
          diarize = true,
          models = listOf(UsedModel("asr-moonshine-tiny-es", "8779ea4", "aa")),
          decoder = PcmChunkDecoder(pcm),
          vad = SileroVadSession(engines.vad),
          asr = MoonshineAsrRunner(engines.asr),
          diarizer = diar
        )
        val out = job.run()
        assertTrue("expected Ok, got $out", out is TranscriptionOutcome.Ok)
        val res = (out as TranscriptionOutcome.Ok).result
        println("TranscriptionRealEnginesTest: iv05 segments=${res.segments.size}")
        assertTrue("RED: expected speech segments on iv05, got 0", res.segments.isNotEmpty())
        assertTrue("expected diarized", res.diarized)
        assertTrue("every segment needs a speaker", res.segments.all { !it.speaker.isNullOrBlank() })
      } finally {
        dir.deleteRecursively()
      }
    } finally {
      try { engines.vad.close() } catch (_: Exception) {}
      try { engines.asr.close() } catch (_: Exception) {}
      AsrOrt.releaseAll()
    }
  }

  private fun createTempDir(prefix: String): File {
    return java.nio.file.Files.createTempDirectory(prefix).toFile()
  }
}
