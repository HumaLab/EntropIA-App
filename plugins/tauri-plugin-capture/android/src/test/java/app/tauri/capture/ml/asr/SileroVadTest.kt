package app.tauri.capture.ml.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1 S4/S8: pure streaming-VAD logic tests (no ORT, no models).
 * [VadTrigger] ports sherpa-onnx 2.0.3 `SileroVadModel::IsSpeech`
 * (v5: 512-sample shift, 0.5 threshold, 0.35 negative hold, 0.2 s
 * min-speech, 0.3 s min-silence); [VadSegmenter] ports
 * `VoiceActivityDetector::AcceptWaveform/Flush` (576-sample windows,
 * 1152-sample backtrack, silence trimming); [SileroVad.postProcess]
 * ports the `vad_segment.py` tail (0.15 s pad, <0.25 s merge,
 * <0.2 s drop). Bench params: threshold 0.5, min_silence 0.3 s,
 * min_speech 0.2 s, max_speech 25 s, window 512 @16 kHz.
 */
class SileroVadTest {

  // ---- VadTrigger: sherpa IsSpeech ----

  @Test
  fun `speech needs min-speech continuous windows before triggering`() {
    // min_speech 3200 samples, 512 shift: temp_start lands on the 1st
    // window (current 512), so the 8th window over threshold is the
    // first true (8*512 - 512 = 3584 >= 3200; the 7th gives 3072).
    val t = VadTrigger()
    repeat(7) { assertEquals(false, t.isSpeech(0.9f)) }
    assertEquals(true, t.isSpeech(0.9f))
    assertEquals(true, t.isSpeech(0.9f))
  }

  @Test
  fun `short blips below min-speech never trigger`() {
    val t = VadTrigger()
    repeat(3) { t.isSpeech(0.9f) }
    assertEquals(false, t.isSpeech(0.1f))
    // The blip is forgotten: a fresh run needs 8 again.
    repeat(7) { t.isSpeech(0.9f) }
    assertEquals(true, t.isSpeech(0.9f))
  }

  @Test
  fun `hold between neg threshold and threshold while triggered`() {
    val t = VadTrigger()
    repeat(8) { t.isSpeech(0.9f) }
    // 0.35 neg hold: 0.4 is silence-ish but keeps speaking.
    assertEquals(true, t.isSpeech(0.4f))
    assertEquals(true, t.isSpeech(0.36f))
  }

  @Test
  fun `silence longer than min-silence ends the segment`() {
    val t = VadTrigger()
    repeat(8) { t.isSpeech(0.9f) }
    // min_silence 4800 samples: windows 1..10 of hard silence keep
    // returning true ((k-1)*512 < 4800), the 11th ends it.
    repeat(10) { assertEquals(true, t.isSpeech(0.0f)) }
    assertEquals(false, t.isSpeech(0.0f))
    assertEquals(false, t.isSpeech(0.0f))
  }

  @Test
  fun `retrigger clears the pending silence end`() {
    val t = VadTrigger()
    repeat(8) { t.isSpeech(0.9f) }
    repeat(5) { t.isSpeech(0.0f) }
    // Speech again before min-silence elapses: still speaking, and the
    // pending end is cleared (no spurious segment boundary).
    assertEquals(true, t.isSpeech(0.9f))
    assertEquals(true, t.isSpeech(0.9f))
  }

  // ---- VadSegmenter: detector-level queue ----

  @Test
  fun `segment start backtracks two windows plus min-speech`() {
    // 10 silence windows (tail 5120, stale-trimmed head 768), then
    // speech: start = max(5632 - 1152 - 3200, 768) = 1280.
    val s = VadSegmenter()
    val out = mutableListOf<SileroVad.RawSegment>()
    repeat(10) { out += s.accept(false) }
    assertTrue(out.isEmpty())
    repeat(10) { out += s.accept(true) }
    repeat(11) { out += s.accept(false) }
    assertEquals(1, out.size)
    assertEquals(1280L, out.single().startSample)
    // End: the first silence accept already advances the tail past the
    // 10 speech windows (tail 10752); the segment ends one min-silence
    // (4800) before that drain point.
    assertEquals(10752L - 4800L, out.single().endSample)
  }

  @Test
  fun `flush emits the open segment including unwindowed tail`() {
    val s = VadSegmenter()
    val out = mutableListOf<SileroVad.RawSegment>()
    repeat(3) { out += s.accept(false) }
    repeat(10) { out += s.accept(true) }
    assertTrue(out.isEmpty())
    val flushed = s.flush(remainingSamples = 100)
    assertEquals(1, flushed.size)
    assertEquals(0L, flushed.single().startSample)
    // Tail at flush: 13 shifts (6656) + 100 leftover samples.
    assertEquals(6656L + 100L, flushed.single().endSample)
  }

  @Test
  fun `flush with no speech emits nothing`() {
    val s = VadSegmenter()
    repeat(5) { s.accept(false) }
    assertTrue(s.flush(remainingSamples = 0).isEmpty())
  }

  // ---- VadFramer: 576-sample windows, 512 shift ----

  @Test
  fun `framer emits one overlapped window per 512 shift`() {
    val f = VadFramer()
    val ramp = FloatArray(512) { it.toFloat() }
    assertTrue(f.accept(ramp).isEmpty())
    val ramp2 = FloatArray(512) { 1000f + it }
    val windows = f.accept(ramp2)
    assertEquals(1, windows.size)
    assertEquals(576, windows.single().size)
    // Window = first 512 of ramp + first 64 of ramp2.
    assertEquals(0f, windows.single()[0])
    assertEquals(511f, windows.single()[511])
    assertEquals(1000f, windows.single()[512])
    assertEquals(1063f, windows.single()[575])
    // Leftover advances by the 512 shift (sherpa keeps last_[512..]).
    assertEquals(512, f.pending())
  }

  // ---- postProcess: pad / merge / drop like vad_segment.py ----

  @Test
  fun `short crumbs are dropped`() {
    // 100 samples pad to 0.15625 s < 0.2 s (the bench drops merged
    // segments under 0.2 s; padding keeps anything longer).
    val segs = listOf(SileroVad.RawSegment(0L, 100L))
    assertTrue(SileroVad.postProcess(segs).isEmpty())
  }

  @Test
  fun `pad then merge then drop`() {
    // [0,1s] and [1.0625s,1.875s]: padded they overlap
    // ([0,1.15s],[0.9125s,2.025s]) and merge into one.
    val segs = listOf(
      SileroVad.RawSegment(0L, 16000L),
      SileroVad.RawSegment(17000L, 30000L)
    )
    val out = SileroVad.postProcess(segs)
    assertEquals(1, out.size)
    assertEquals(0.0, out.single().startS, 1e-9)
    assertEquals(2.025, out.single().endS, 1e-9)
  }

  @Test
  fun `distant segments stay apart`() {
    val segs = listOf(
      SileroVad.RawSegment(0L, 16000L),
      SileroVad.RawSegment(160000L, 176000L)
    )
    val out = SileroVad.postProcess(segs)
    assertEquals(2, out.size)
    assertEquals(0.0, out[0].startS, 1e-9)
    assertEquals(1.15, out[0].endS, 1e-9)
    assertEquals(9.85, out[1].startS, 1e-9)
    assertEquals(11.15, out[1].endS, 1e-9)
  }
}
