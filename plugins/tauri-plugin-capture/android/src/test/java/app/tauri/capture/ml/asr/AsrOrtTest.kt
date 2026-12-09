package app.tauri.capture.ml.asr

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * transcripcion S4: [AsrOrt] thread budget.
 *
 * S22 bench measured ASR with 4 intra-op threads (t4 ~= t2, never worse),
 * so the Moonshine sessions run min(4, procs); VAD keeps 1-2 (here: 2,
 * its session shape never benefited) and every other id stays at 2.
 * Pure and JVM-tested: the budget is a pure function of the engine id.
 */
class AsrOrtTest {

  @Test
  fun `moonshine engine ids use more threads, vad and others stay at two`() {
    val procs = maxOf(1, Runtime.getRuntime().availableProcessors())
    val asrThreads = minOf(4, procs)
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.MODEL_ID))
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.ENGINE_FRONTEND))
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.ENGINE_ENCODER))
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.ENGINE_ADAPTER))
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.ENGINE_CROSS_KV))
    assertEquals(asrThreads, AsrOrt.intraOpThreadsFor(MoonshineAsr.ENGINE_DECODER))
    // VAD keeps its 1-2 budget; OCR and unknown ids never ran here.
    assertEquals(2, AsrOrt.intraOpThreadsFor(SileroVad.MODEL_ID))
    assertEquals(2, AsrOrt.intraOpThreadsFor("ocr-det"))
    assertEquals(2, AsrOrt.intraOpThreadsFor("something-else"))
  }
}
