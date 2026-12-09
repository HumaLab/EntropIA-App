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

  private class FakeVad(private val timed: List<TimedSpeech>) : VadSession {
    val seen = mutableListOf<FloatArray>()
    override fun accept(chunk: FloatArray): List<RawSpeech> {
      seen.add(chunk)
      return emptyList()
    }
    override fun finish(): List<TimedSpeech> = timed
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
    timed: List<TimedSpeech> = listOf(TimedSpeech(0.5, 2.0)),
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
      vad = FakeVad(timed),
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
    val (j, _) = job(dir)
    val out = j.run()
    val ok = out as TranscriptionOutcome.Ok
    assertEquals(1, ok.result.segments.size)
    assertEquals(500L, ok.result.segments[0].startMs)
    assertEquals(2000L, ok.result.segments[0].endMs)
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
    val (j, _) = job(dir, chunks = many, timed = listOf(TimedSpeech(0.0, 75.0)), texts = listOf("a", "b", "c"))
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(3, ok.result.segments.size)
    assertEquals(0L, ok.result.segments[0].startMs)
    assertEquals(30000L, ok.result.segments[0].endMs)
    assertEquals(30000L, ok.result.segments[1].startMs)
    assertEquals(60000L, ok.result.segments[1].endMs)
    assertEquals(60000L, ok.result.segments[2].startMs)
    assertEquals(75000L, ok.result.segments[2].endMs)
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
    val timed = listOf(TimedSpeech(0.0, 10.0), TimedSpeech(10.0, 20.0))
    val (j, _) = job(dir, chunks = List(20) { oneSec() }, timed = timed, texts = listOf("uno", "dos"), diarize = true, turns = turns)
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
    val (j, _) = job(dir, timed = listOf(TimedSpeech(0.0, 5.0)), texts = listOf("x"), diarize = true, turns = turns)
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals("1", ok.result.segments[0].speaker)
    dir.deleteRecursively()
  }

  @Test
  fun `empty and whitespace asr results are dropped`() {
    val dir = tmpDir()
    val timed = listOf(TimedSpeech(0.0, 1.0), TimedSpeech(1.0, 2.0), TimedSpeech(2.0, 3.0))
    val (j, _) = job(
      dir,
      chunks = listOf(oneSec(), oneSec(), oneSec()),
      timed = timed,
      texts = listOf("", "   ", "vale")
    )
    val ok = j.run() as TranscriptionOutcome.Ok
    assertEquals(1, ok.result.segments.size)
    assertEquals("vale", ok.result.segments[0].text)
    assertEquals(2000L, ok.result.segments[0].startMs)
    dir.deleteRecursively()
  }

  @Test
  fun `progress is monotonic and ends at 100`() {
    val dir = tmpDir()
    val seen = mutableListOf<TranscriptionProgress>()
    val turns = listOf(DiarTurn(0L, 2000L, 0))
    val (j, _) = job(
      dir, timed = listOf(TimedSpeech(0.0, 1.0), TimedSpeech(1.0, 2.0)),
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
}
