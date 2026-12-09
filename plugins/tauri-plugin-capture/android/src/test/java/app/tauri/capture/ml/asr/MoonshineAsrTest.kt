package app.tauri.capture.ml.asr

import app.tauri.capture.ml.ModelCatalog
import app.tauri.capture.ml.OnnxEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.text.Normalizer

/**
 * T1 S3/S4/S8: Moonshine parity against the desktop bench
 * (gated: needs `ENTROPIA_ASR_MODELS`, e.g.
 * `/tmp/entropia-ml/asr/models`, plus the bench inputs/refs under
 * `/tmp/entropia-ml/asr`).
 *
 * Runs the same 20 FLEURS es_419 utterances (the float32 manifest
 * WAVs the desktop bench transcribed — the PCM_16 staging copies the
 * S22 ran quantize one borderline utterance, so staging is the wrong
 * reference input here) through [MoonshineAsr] and asserts token ids
 * equal the freshly computed desktop ids
 * (`moonshine-int8.utt20.float-ids.json`, same ORT 1.32.0, same
 * graphs, greedy) and transcripts equal the desktop outputs
 * (`results/moonshine-int8.test.jsonl`): the one known single-space
 * divergence (utt 10084850086754329587, desktop `¿cierto?` vs device
 * `¿ cierto?`) stays allowed in that form, and corpus WER is 0.0339.
 */
class MoonshineAsrTest {

  private data class Utt(val id: String, val wav: File, val ref: String, val desktopHyp: String)

  private data class Layout(
    val modelDir: File,
    val utts: List<Utt>,
    val expectedIds: Map<String, List<Int>>
  )

  private fun layout(): Layout? {
    val base = (System.getenv("ENTROPIA_ASR_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ASR_MODELS", base.isNotBlank())
    val modelsDir = File(base)
    val asr = modelsDir.parentFile?.parentFile?.let { File(it, "asr") }
    Assume.assumeTrue("cannot locate /tmp/entropia-ml/asr", asr != null && asr.isDirectory)
    asr!!
    val modelDir = File(modelsDir, "moonshine-streaming-tiny-es")
    Assume.assumeTrue("missing $modelDir", File(modelDir, MoonshineAsr.FILE_DECODER).isFile)
    val manifest = File(asr, "data/fleurs_es419_test/manifest.jsonl")
    Assume.assumeTrue("missing $manifest", manifest.isFile)
    val rows = File(asr, "results/moonshine-int8.test.jsonl")
    Assume.assumeTrue("missing $rows", rows.isFile)
    val rowMap = linkedMapOf<String, Pair<String, String>>()
    rows.forEachLine { line ->
      if (line.isNotBlank()) {
        val id = jsonString(line, "id") ?: return@forEachLine
        val ref = jsonString(line, "ref") ?: ""
        val hyp = jsonString(line, "hyp") ?: ""
        rowMap[id] = ref to hyp
      }
    }
    Assume.assumeTrue("no desktop rows", rowMap.isNotEmpty())
    // Same 20 utterances the device bench staged (first 20 manifest rows).
    val utts = manifest.readLines().take(20).map { line ->
      val id = jsonString(line, "id") ?: throw AssertionError("manifest row without id")
      val wav = jsonString(line, "wav") ?: throw AssertionError("$id without wav")
      val row = rowMap[id] ?: throw AssertionError("no desktop row for $id")
      Utt(id, File(wav), row.first, row.second)
    }
    Assume.assumeTrue("expected 20 bench utterances", utts.size == 20)
    for (u in utts) Assume.assumeTrue("missing ${u.wav}", u.wav.isFile)
    val fixture = File(asr, "moonshine-int8.utt20.float-ids.json")
    Assume.assumeTrue("missing $fixture (see dump_float_ids)", fixture.isFile)
    val expectedIds = linkedMapOf<String, List<Int>>()
    val text = fixture.readText()
    for (u in utts) {
      val ids = jsonIntsInObject(text, u.id)
      Assume.assumeTrue("no fixture ids for ${u.id}", ids.isNotEmpty())
      expectedIds[u.id] = ids
    }
    return Layout(modelDir, utts, expectedIds)
  }

  private fun engine(layout: Layout): Pair<MoonshineAsr, MoonshineTokenizer> {
    val spec = ModelCatalog.byId("asr-moonshine-tiny-es")
    Assume.assumeTrue("catalog lacks asr-moonshine-tiny-es", spec != null)
    spec!!
    val shas = spec.files.associate { it.name to it.sha256 }
    val tokFile = File(layout.modelDir, MoonshineAsr.FILE_TOKENIZER)
    Assume.assumeTrue("missing $tokFile", tokFile.isFile)
    val tok = when (val t = MoonshineTokenizer.load(tokFile)) {
      is MoonshineTokenizer.Outcome.Ok -> t.value
      is MoonshineTokenizer.Outcome.Err -> throw AssertionError(t.failure)
    }
    val asr = when (val l = MoonshineAsr.load(layout.modelDir, shas, tok)) {
      is OnnxEngine.Outcome.Ok -> l.value
      is OnnxEngine.Outcome.Err -> throw AssertionError((l as OnnxEngine.Outcome.Err).failure.reason)
    }
    return asr to tok
  }

  @Test
  fun `too-long input is rejected before the frontend runs`() {
    val l = layout() ?: return
    val (asr, _) = engine(l)
    try {
      val over = FloatArray((MoonshineAsr.MAX_POS + 1) * MoonshineAsr.FRAME_SAMPLES)
      val out = asr.transcribe(over)
      assertTrue("expected Err, got $out", out is OnnxEngine.Outcome.Err)
      val reason = (out as OnnxEngine.Outcome.Err).failure.reason
      assertTrue("R3-005: $reason", reason.contains("MAX_POS"))
      assertTrue("no session may load on rejection", AsrOrt.cachedCount() == 0)
    } finally {
      asr.close()
      AsrOrt.releaseAll()
    }
  }

  @Test
  fun `twenty fleurs utterances match the desktop outputs with wer 0_0339`() {
    val l = layout() ?: return
    val (asr, _) = engine(l)
    try {
      var exact = 0
      var refWords = 0
      var edits = 0
      for (u in l.utts) {
        val id = u.id
        val pcm = readMonoFloat(u.wav)
        val out = asr.transcribe(pcm)
        assertTrue("$id: expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
        val res = (out as OnnxEngine.Outcome.Ok).value
        assertTrue("$id: truncated", !res.truncated)
        val wantIds = l.expectedIds[id]!!
        assertEquals("$id: token ids differ from the desktop run", wantIds, res.tokenIds)
        if (id == KNOWN_ID && res.text != u.desktopHyp) {
          // The one known device-vs-desktop divergence stays allowed
          // in its single-space form only (float inputs reproduce the
          // desktop text; this branch is not expected to run).
          assertEquals(
            "$id: only the known space divergence may differ",
            u.desktopHyp.filter { !it.isWhitespace() },
            res.text.filter { !it.isWhitespace() }
          )
        } else {
          assertEquals("$id: transcript differs from desktop", u.desktopHyp, res.text)
          exact++
        }
        val refW = normWords(u.ref)
        val hypW = normWords(res.text)
        refWords += refW.size
        edits += wordEdits(refW, hypW)
      }
      println("MoonshineAsrTest: exact=$exact/20 refWords=$refWords edits=$edits")
      assertTrue("expected >= 19 exact transcript matches, got $exact", exact >= 19)
      val wer = edits.toDouble() / refWords.coerceAtLeast(1)
      assertEquals(0.0339, Math.round(wer * 10000.0) / 10000.0, 0.0)
    } finally {
      asr.close()
      AsrOrt.releaseAll()
    }
  }

  // ---- helpers (pure, JVM-tested through the parity test above) ----

  private fun jsonString(line: String, key: String): String? {
    val m = Regex("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(line) ?: return null
    return unescape(m.groupValues[1])
  }

  /** Ids for one utterance inside the fixture object (`"<id>": {"ids": [...]}`). */
  private fun jsonIntsInObject(text: String, id: String): List<Int> {
    val start = text.indexOf("\"$id\"")
    if (start < 0) return emptyList()
    val m = Regex("\"ids\"\\s*:\\s*\\[([^\\]]*)\\]").find(text, start) ?: return emptyList()
    if (m.range.first - start > 400) return emptyList()
    return m.groupValues[1].split(",").mapNotNull { it.trim().toIntOrNull() }
  }

  private fun unescape(s: String): String {
    val sb = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
      val c = s[i]
      if (c != '\\' || i + 1 >= s.length) {
        sb.append(c)
        i++
        continue
      }
      when (s[i + 1]) {
        '"', '\\', '/' -> {
          sb.append(s[i + 1])
          i += 2
        }
        'n' -> {
          sb.append('\n')
          i += 2
        }
        'u' -> {
          val code = s.substring(i + 2, minOf(i + 6, s.length)).toIntOrNull(16)
          if (code == null) {
            sb.append(c)
            i++
          } else {
            sb.append(code.toChar())
            i += 6
          }
        }
        else -> {
          sb.append(c)
          i++
        }
      }
    }
    return sb.toString()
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

  /** Mono 16 kHz WAV reader (PCM_16 and FLOAT32, the bench manifest form). */
  private fun readMonoFloat(wav: File): FloatArray {
    val bytes = wav.readBytes()
    assertTrue("not RIFF", bytes.size > 44 && bytes[0] == 'R'.code.toByte() && bytes[8] == 'W'.code.toByte())
    var pos = 12
    var dataOff = -1
    var dataLen = 0
    var audioFormat = -1
    var channels = -1
    var bits = -1
    while (pos + 8 <= bytes.size) {
      val size = ((bytes[pos + 4].toInt() and 0xFF)) or
        ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
        ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      val tag = String(bytes, pos, 4, Charsets.US_ASCII)
      if (tag == "fmt " && size >= 16) {
        audioFormat = (bytes[pos + 8].toInt() and 0xFF) or ((bytes[pos + 9].toInt() and 0xFF) shl 8)
        channels = (bytes[pos + 10].toInt() and 0xFF) or ((bytes[pos + 11].toInt() and 0xFF) shl 8)
        bits = (bytes[pos + 22].toInt() and 0xFF) or ((bytes[pos + 23].toInt() and 0xFF) shl 8)
      }
      if (tag == "data") {
        dataOff = pos + 8
        dataLen = size
        break
      }
      pos += 8 + size + (size and 1)
    }
    assertTrue("no data chunk in $wav", dataOff >= 0)
    assertEquals("mono 16kHz expected in $wav", 1 to 16000, channels to sampleRateOf(bytes))
    return when {
      audioFormat == 1 && bits == 16 -> {
        val n = minOf(dataLen, bytes.size - dataOff) / 2
        FloatArray(n) { i ->
          val lo = bytes[dataOff + 2 * i].toInt() and 0xFF
          val hi = bytes[dataOff + 2 * i + 1].toInt()
          ((hi shl 8) or lo).toShort().toFloat() / 32768f
        }
      }
      audioFormat == 3 && bits == 32 -> {
        val n = minOf(dataLen, bytes.size - dataOff) / 4
        FloatArray(n) { i ->
          val b = dataOff + 4 * i
          val v = (bytes[b].toInt() and 0xFF) or
            ((bytes[b + 1].toInt() and 0xFF) shl 8) or
            ((bytes[b + 2].toInt() and 0xFF) shl 16) or
            (bytes[b + 3].toInt() shl 24)
          Float.fromBits(v)
        }
      }
      else -> throw AssertionError("unsupported wav format $audioFormat/$bits in $wav")
    }
  }

  private fun sampleRateOf(bytes: ByteArray): Int {
    var pos = 12
    while (pos + 8 <= bytes.size) {
      val size = ((bytes[pos + 4].toInt() and 0xFF)) or
        ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
        ((bytes[pos + 6].toInt() and 0xFF) shl 16) or
        ((bytes[pos + 7].toInt() and 0xFF) shl 24)
      if (String(bytes, pos, 4, Charsets.US_ASCII) == "fmt " && size >= 16) {
        return (bytes[pos + 12].toInt() and 0xFF) or
          ((bytes[pos + 13].toInt() and 0xFF) shl 8) or
          ((bytes[pos + 14].toInt() and 0xFF) shl 16) or
          ((bytes[pos + 15].toInt() and 0xFF) shl 24)
      }
      pos += 8 + size + (size and 1)
    }
    return -1
  }

  companion object {
    const val KNOWN_ID = "10084850086754329587"
  }
}
