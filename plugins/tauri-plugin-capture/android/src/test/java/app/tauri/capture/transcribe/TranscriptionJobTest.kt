package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * T5 S4/S5/S6: [TranscriptionJob] with fakes (JVM, no Android/ORT).
 * Pins segment timing math, >30 s splitting, speaker assignment by
 * largest time overlap (ties included), empty-text drop, monotonic
 * progress, cancellation temp-file cleanup and stable error codes.
 */
class TranscriptionJobTest {

  private class FakeDecoder(
    private val chunks: List<FloatArray>,
    private val totalMs: Long = 2000L,
    private val error: Exception? = null
  ) : TranscriptionDecoder {
    var calls = 0
    override fun decode(
      file: File,
      onChunk: (FloatArray) -> Unit,
      onProgress: (decodedMs: Long, totalMs: Long) -> Unit,
      isCancelled: () -> Boolean
    ) {
      calls++
      if (error != null) throw error
      var done = 0L
      for (chunk in chunks) {
        if (isCancelled()) throw TranscriptionCancelledException()
        onChunk(chunk)
        done += chunk.size * 1000L / 16000L
        onProgress(done, totalMs)
      }
    }
  }

  /**
   * R3-002: mirrors the real pairing — [acceptSpans] are the raw
   * spans completed during decode (returned once, on the first
   * chunk), [tail] is the undelivered flush remainder (raw). The job
   * must accumulate both and post-process the unified history.
   */
  private class FakeVad(
    private val tail: List<RawSpeech> = emptyList(),
    private val acceptSpans: List<RawSpeech> = emptyList()
  ) : VadSession {
    val seen = mutableListOf<FloatArray>()
    private var servedAccept = false
    override fun accept(chunk: FloatArray): List<RawSpeech> {
      seen.add(chunk)
      if (!servedAccept && acceptSpans.isNotEmpty()) {
        servedAccept = true
        return acceptSpans
      }
      return emptyList()
    }
    override fun finish(): List<RawSpeech> = tail
  }

  private class FakeAsr(private val texts: List<String>) : AsrRunner {
    val seen = mutableListOf<FloatArray>()
    override fun transcribe(segment16k: FloatArray): String {
      seen.add(segment16k)
      val i = seen.size - 1
      return texts.getOrElse(i) { texts.lastOrNull() ?: "" }
    }
  }

  private class FakeDiarizer(private val turns: List<DiarTurn>) : DiarRunner {
    var calls = 0
    override fun diarize(
      source: PcmSourceRef,
      onProgress: (done: Int, total: Int) -> Unit,
      isCancelled: () -> Boolean
    ): DiarOutcome {
      calls++
      onProgress(1, 1)
      return DiarOutcome.Ok(turns)
    }
  }

  private fun tmpDir(): File = Files.createTempDirectory("tjob").toFile()

  private fun oneSec(): FloatArray = FloatArray(16000) { 0.1f }

  private fun job(
    dir: File,
    chunks: List<FloatArray> = listOf(oneSec(), oneSec()),
    tail: List<RawSpeech> = listOf(RawSpeech(8000, 32000)),
    acceptSpans: List<RawSpeech> = emptyList(),
    texts: List<String> = listOf("hola mundo"),
    diarize: Boolean = false,
    turns: List<DiarTurn> = emptyList(),
    missing: List<String> = emptyList(),
    decoderError: Exception? = null,
    isCancelled: () -> Boolean = { false },
    onProgress: (TranscriptionProgress) -> Unit = {}
  ): Pair<TranscriptionJob, FakeDiarizer> {
    val diar = FakeDiarizer(turns)
    val j = TranscriptionJob(
      audioFile = File(dir, "in.aac").apply { writeText("fake") },
      cacheDir = dir,
      diarize = diarize,
      missingModelIds = missing,
      models = listOf(UsedModel("asr-moonshine-tiny-es", "8779ea4", "aa")),
      decoder = FakeDecoder(chunks, error = decoderError),
      vad = FakeVad(tail, acceptSpans),
      asr = FakeAsr(texts),
      diarizer = diar,
      onProgress = onProgress,
      isCancelled = isCancelled
    )
    return j to diar
  }

  @Test
  fun `segment timing maps vad seconds to absolute ms`() {
    val dir = tmpDir()
    // Raw 0.5..2.0 s pads to 0.35..2.15 s (0.15 s each side).
    val (j, _) = job(dir)
    val out = j.run()
    val ok = out as TranscriptionOutcome.Ok
    assertEquals(1, ok.result.segments.size)
    assertEquals(350L, ok.result.segments[0].startMs)
    assertEquals(2150L, ok.result.segments[0].endMs)
    assertEquals("hola mundo", ok.result.segments[0].text)
    assertEquals(null, ok.result.segments[0].speaker)
    assertEquals(false, ok.result.diarized)
    assertEquals(listOf(UsedModel("asr-moonshine-tiny-es", "8779ea4", "aa")), ok.result.models)
    dir.deleteRecursively()
  }

  @Test
  fun `speech longer than 30s splits into sequential pieces`() {
    val dir = tmpDir()
    val many = List(80) { oneSec() }
    // Raw 0..75 s pads to 0..75.15 s, then splits every 30 s.
    val (j, _) = job(dir, chunks = many, tail = listOf(RawSpeech(0, 75 * 16000L)), texts = listOf("a", "b", "c"))
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(3, ok.result.segments.size)
    assertEquals(0L, ok.result.segments[0].startMs)
    assertEquals(30000L, ok.result.segments[0].endMs)
    assertEquals(30000L, ok.result.segments[1].startMs)
    assertEquals(60000L, ok.result.segments[1].endMs)
    assertEquals(60000L, ok.result.segments[2].startMs)
    assertEquals(75150L, ok.result.segments[2].endMs)
    assertEquals(listOf("a", "b", "c"), ok.result.segments.map { it.text })
    dir.deleteRecursively()
  }

  @Test
  fun `speaker is the largest time overlap and labels follow first appearance`() {
    val dir = tmpDir()
    val turns = listOf(
      DiarTurn(0L, 9000L, 5),
      DiarTurn(8000L, 20000L, 3)
    )
    // Two raws with a real gap (pad 0.15 s each side keeps them apart:
    // 0..9.15 s and 10.45..20.15 s) so the unified post-process keeps 2.
    val tail = listOf(RawSpeech(0, 9 * 16000L), RawSpeech((10.6 * 16000).toLong(), 20 * 16000L))
    val (j, _) = job(dir, chunks = List(20) { oneSec() }, tail = tail, texts = listOf("uno", "dos"), diarize = true, turns = turns)
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(true, ok.result.diarized)
    // S1 overlaps spk5 9 s vs spk3 2 s -> first label "1"; S2 overlaps
    // spk3 10 s -> new speaker -> "2".
    assertEquals("1", ok.result.segments[0].speaker)
    assertEquals("2", ok.result.segments[1].speaker)
    dir.deleteRecursively()
  }

  @Test
  fun `overlap ties break toward the smaller diar speaker`() {
    val dir = tmpDir()
    val turns = listOf(
      DiarTurn(0L, 5000L, 7),
      DiarTurn(0L, 5000L, 2)
    )
    val (j, _) = job(dir, tail = listOf(RawSpeech(0, 5 * 16000L)), texts = listOf("x"), diarize = true, turns = turns)
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals("1", ok.result.segments[0].speaker)
    dir.deleteRecursively()
  }

  @Test
  fun `empty and whitespace asr results are dropped`() {
    val dir = tmpDir()
    // Three raws with gaps (pad keeps them apart): 0..1.15, 2.35..3.65, 4.85..6.15 s.
    val tail = listOf(RawSpeech(0, 16000L), RawSpeech(40000, 56000L), RawSpeech(80000, 96000L))
    val (j, _) = job(
      dir,
      chunks = List(7) { oneSec() },
      tail = tail,
      texts = listOf("", "   ", "vale")
    )
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(1, ok.result.segments.size)
    assertEquals("vale", ok.result.segments[0].text)
    assertEquals(4850L, ok.result.segments[0].startMs)
    dir.deleteRecursively()
  }

  @Test
  fun `progress is monotonic and ends at 100`() {
    val dir = tmpDir()
    val seen = mutableListOf<TranscriptionProgress>()
    val turns = listOf(DiarTurn(0L, 2000L, 0))
    // Two raws with a gap so post-process keeps 2 pieces.
    val tail = listOf(RawSpeech(0, 16000L), RawSpeech(40000, 56000L))
    val (j, _) = job(
      dir, chunks = List(4) { oneSec() }, tail = tail,
      texts = listOf("a", "b"), diarize = true, turns = turns, onProgress = { seen.add(it) }
    )
    j.run()
    assertTrue(seen.isNotEmpty())
    assertEquals(0, seen.first().percent)
    assertEquals(100, seen.last().percent)
    for (i in 1 until seen.size) {
      assertTrue("progress went backwards at $i: ${seen[i - 1]} -> ${seen[i]}", seen[i].percent >= seen[i - 1].percent)
    }
    val phases = seen.map { it.phase }.toSet()
    assertTrue(phases.contains(TranscriptionPhases.DECODING))
    assertTrue(phases.contains(TranscriptionPhases.TRANSCRIBING))
    assertTrue(phases.contains(TranscriptionPhases.DIARIZING))
    dir.deleteRecursively()
  }

  @Test
  fun `cancellation deletes the temp pcm file`() {
    val dir = tmpDir()
    var calls = 0
    val (j, _) = job(dir, isCancelled = { ++calls > 1 })
    val out = j.run()
    assertTrue(out is TranscriptionOutcome.Err)
    assertEquals(TranscriptionErrors.CANCELLED, (out as TranscriptionOutcome.Err).code)
    assertTrue(dir.listFiles { f -> f.name.endsWith(".pcm32f") }.isNullOrEmpty())
    dir.deleteRecursively()
  }

  @Test
  fun `missing models report models_missing with the ids`() {
    val dir = tmpDir()
    val (j, diar) = job(dir, missing = listOf("vad-silero-v5", "diar-pyannote-seg-3"))
    val out = j.run() as TranscriptionOutcome.Err
    assertEquals(TranscriptionErrors.MODELS_MISSING, out.code)
    assertEquals(listOf("vad-silero-v5", "diar-pyannote-seg-3"), out.missingModelIds)
    assertEquals(0, diar.calls)
    dir.deleteRecursively()
  }

  @Test
  fun `unreadable audio maps io and illegal argument failures`() {
    for (err in listOf(java.io.IOException("no"), IllegalArgumentException("no frames"))) {
      val dir = tmpDir()
      val (j, _) = job(dir, decoderError = err)
      val out = j.run() as TranscriptionOutcome.Err
      assertEquals(TranscriptionErrors.AUDIO_UNREADABLE, out.code)
      assertTrue(dir.listFiles { f -> f.name.endsWith(".pcm32f") }.isNullOrEmpty())
      dir.deleteRecursively()
    }
  }

  @Test
  fun `diarizer with no turns still labels one speaker`() {
    val dir = tmpDir()
    val (j, _) = job(dir, diarize = true, turns = emptyList(), texts = listOf("solo"))
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals("1", ok.result.segments[0].speaker)
    dir.deleteRecursively()
  }

  @Test
  fun `pure split helper clamps at the end`() {
    assertEquals(
      listOf(0.0 to 30.0, 30.0 to 60.0, 60.0 to 75.0),
      splitLongSegment(0.0, 75.0)
    )
    assertEquals(listOf(1.0 to 2.0), splitLongSegment(1.0, 2.0))
    assertEquals(emptyList<Pair<Double, Double>>(), splitLongSegment(2.0, 2.0))
  }

  @Test
  fun `pure speaker assignment documents the rule`() {
    val segs = listOf(
      TranscriptPiece(0L, 4000L, "a", null),
      TranscriptPiece(4000L, 8000L, "b", null)
    )
    val turns = listOf(
      DiarTurn(0L, 8000L, 9),
      DiarTurn(0L, 3000L, 4)
    )
    // First segment: spk9 overlaps 4 s > spk4 3 s -> "1" (diar 9).
    // Second: spk9 4 s > spk4 0 s -> same diar speaker -> still "1".
    assertEquals(listOf("1", "1"), assignSpeakers(segs, turns))
  }

  @Test
  fun `accept spans plus flush tail combine into full history`() {
    // R3-002: the fake returns one raw span from accept (0.5..2.0 s)
    // and only the tail from finish (3.0..4.0 s). The old job
    // discarded accept and derived everything from finish, yielding
    // a single 2.85..4.15 s piece; the fixed job keeps both.
    val dir = tmpDir()
    val (j, _) = job(
      dir,
      chunks = List(5) { oneSec() },
      tail = listOf(RawSpeech(3 * 16000L, 4 * 16000L)),
      acceptSpans = listOf(RawSpeech((0.5 * 16000).toLong(), 2 * 16000L)),
      texts = listOf("uno", "dos")
    )
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(2, ok.result.segments.size)
    assertEquals(listOf("uno", "dos"), ok.result.segments.map { it.text })
    assertEquals(350L, ok.result.segments[0].startMs)
    assertEquals(2150L, ok.result.segments[0].endMs)
    assertEquals(2850L, ok.result.segments[1].startMs)
    assertEquals(4150L, ok.result.segments[1].endMs)
    dir.deleteRecursively()
  }

  @Test
  fun `postProcessVad mirrors SileroVad postProcess`() {
    // The job stays ORT-free by mirroring SileroVad.postProcess; pin
    // the pairing on the same raws (pad/merge/drop incl. clamp at 0).
    val raws = listOf(
      RawSpeech(0L, 100L),
      RawSpeech(0L, 16000L),
      RawSpeech(17000L, 30000L),
      RawSpeech(160000L, 176000L)
    )
    val ours = postProcessVad(raws)
    val want = app.tauri.capture.ml.asr.SileroVad.postProcess(
      raws.map { app.tauri.capture.ml.asr.SileroVad.RawSegment(it.startSample, it.endSample) }
    ).map { TimedSpeech(it.startS, it.endS) }
    assertEquals(want.size, ours.size)
    for (i in want.indices) {
      assertEquals(want[i].startS, ours[i].startS, 1e-9)
      assertEquals(want[i].endS, ours[i].endS, 1e-9)
    }
  }
}
