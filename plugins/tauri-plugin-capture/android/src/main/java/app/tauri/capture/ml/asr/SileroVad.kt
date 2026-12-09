package app.tauri.capture.ml.asr

import app.tauri.capture.ml.OnnxEngine
import java.io.File

/**
 * T1 S4/S8: streaming Silero VAD v5 on the app ORT stack (via [AsrOrt]:
 * [OnnxEngine] only models float32 inputs, while this graph needs the
 * int64 `sr` scalar).
 *
 * Wiring ports `scripts/ml-bench/asr/vad_segment.py` (same params and
 * same sherpa-onnx 2.0.3 layering, verified against
 * `voice-activity-detector.cc` / `silero-vad-model.cc` at v2.0.3):
 * 512-sample shifts of 16 kHz PCM feed 576-sample windows (64 overlap)
 * into `silero_vad.onnx` (`input` [1,576] float, `state` [2,1,128]
 * carried across calls, `sr` int64 scalar); per-window speech
 * probabilities run the sherpa trigger (0.5 threshold, 0.35 negative
 * hold, 0.2 s min-speech, 0.3 s min-silence, 25 s max-speech after
 * which the threshold hardens to 0.9); the detector trims silence,
 * backtracks two windows plus min-speech on onset, and queues raw
 * segments drained per call.
 *
 * Pure streaming API: feed float PCM chunks of any size, get queued
 * raw speech segments (start/end samples, end exclusive); the file is
 * never held whole. [postProcess] applies the bench tail (0.15 s pad,
 * gaps < 0.25 s merged, crumbs < 0.2 s dropped) to the drained raws
 * once the stream ends — exactly like `vad_segment.py` drains the
 * sherpa queue per window and post-processes once.
 */
class SileroVad private constructor(
  private val modelFile: File,
  private val expectedSha256: String
) {

  data class RawSegment(val startSample: Long, val endSample: Long)
  data class TimedSegment(val startS: Double, val endS: Double)

  private val framer = VadFramer()
  private val trigger = VadTrigger()
  private val segmenter = VadSegmenter()
  private var state: AsrOrt.OrtValue.F32 =
    AsrOrt.OrtValue.F32(FloatArray(2 * 1 * 128), longArrayOf(2L, 1L, 128L))

  fun reset() {
    framer.reset()
    trigger.reset()
    segmenter.reset()
    state = AsrOrt.OrtValue.F32(FloatArray(2 * 1 * 128), longArrayOf(2L, 1L, 128L))
  }

  fun accept(samples: FloatArray): OnnxEngine.Outcome<List<RawSegment>> {
    // sherpa AcceptWaveform hardens the trigger once the unconsumed
    // buffer passes max_speech_duration (25 s): long speech splits.
    // Checked per window (the bench feeds 512-sample calls, i.e. one
    // window per check) so chunk size never moves the split point.
    val out = mutableListOf<RawSegment>()
    for (window in framer.accept(samples)) {
      if (segmenter.bufferedSamples > MAX_SPEECH_SAMPLES) {
        trigger.threshold = HARD_THRESHOLD
        trigger.minSilenceSamples = HARD_MIN_SILENCE_SAMPLES
      } else {
        trigger.threshold = THRESHOLD
        trigger.minSilenceSamples = MIN_SILENCE_SAMPLES
      }
      val prob = when (val r = runWindow(window)) {
        is OnnxEngine.Outcome.Err -> return r
        is OnnxEngine.Outcome.Ok -> r.value
      }
      out += segmenter.accept(trigger.isSpeech(prob), trigger.minSilenceSamples)
    }
    return OnnxEngine.Outcome.Ok(out)
  }

  fun flush(): List<RawSegment> = segmenter.flush(framer.pending())

  fun close() = AsrOrt.release(MODEL_ID)

  private fun runWindow(window: FloatArray): OnnxEngine.Outcome<Float> {
    val inputs = listOf(
      AsrOrt.OrtInput.F32("input", window, longArrayOf(1L, window.size.toLong())),
      AsrOrt.OrtInput.F32("state", state.data, state.shape),
      AsrOrt.OrtInput.I64("sr", longArrayOf(SAMPLE_RATE.toLong()), longArrayOf(1L))
    )
    return when (val out = AsrOrt.infer(MODEL_ID, modelFile, expectedSha256, inputs, listOf("output", "stateN"))) {
      is OnnxEngine.Outcome.Err -> out
      is OnnxEngine.Outcome.Ok -> {
        val prob = (out.value[0] as? AsrOrt.OrtValue.F32)?.data?.getOrNull(0)
          ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("vad-silero-v5 output is not float32"))
        val next = out.value[1] as? AsrOrt.OrtValue.F32
          ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("vad-silero-v5 stateN is not float32"))
        state = next
        OnnxEngine.Outcome.Ok(prob)
      }
    }
  }

  companion object {
    const val MODEL_ID = "vad-silero-v5"
    const val FILE_NAME = "silero_vad.onnx"
    const val SAMPLE_RATE = 16000
    const val WINDOW_SHIFT = 512
    const val WINDOW_SIZE = 576
    const val THRESHOLD = 0.5f
    const val NEG_THRESHOLD = -1f
    const val MIN_SPEECH_SAMPLES = 3200
    const val MIN_SILENCE_SAMPLES = 4800
    const val MAX_SPEECH_SAMPLES = 400000
    const val HARD_THRESHOLD = 0.9f
    const val HARD_MIN_SILENCE_SAMPLES = 1600
    const val PAD_S = 0.15
    const val MERGE_GAP_S = 0.25
    const val MIN_LEN_S = 0.2

    fun load(modelFile: File, expectedSha256: String): OnnxEngine.Outcome<SileroVad> {
      if (!modelFile.isFile || !modelFile.canRead()) {
        return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("vad model is not readable: $modelFile"))
      }
      val actual = AsrOrt.sha256Hex(modelFile)
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("cannot hash vad model: $modelFile"))
      if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
        return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Integrity("sha256 mismatch for $MODEL_ID"))
      }
      return OnnxEngine.Outcome.Ok(SileroVad(modelFile, expectedSha256))
    }

    /**
     * The `vad_segment.py` tail over drained raws: pad 0.15 s (clamped
     * at zero), merge gaps < 0.25 s, drop crumbs < 0.2 s. Pure.
     */
    fun postProcess(
      segments: List<RawSegment>,
      sampleRate: Int = SAMPLE_RATE,
      padS: Double = PAD_S,
      mergeGapS: Double = MERGE_GAP_S,
      minLenS: Double = MIN_LEN_S
    ): List<TimedSegment> {
      val padded = segments.map { s ->
        val a = maxOf(0.0, s.startSample.toDouble() / sampleRate - padS)
        val b = s.endSample.toDouble() / sampleRate + padS
        a to b
      }
      val merged = mutableListOf<Pair<Double, Double>>()
      for ((a, b) in padded) {
        val last = merged.lastOrNull()
        if (last != null && a - last.second < mergeGapS) {
          merged[merged.lastIndex] = last.first to maxOf(last.second, b)
        } else {
          merged.add(a to b)
        }
      }
      return merged.filter { (a, b) -> b - a >= minLenS }.map { (a, b) -> TimedSegment(a, b) }
    }
  }
}

/**
 * Ports `SileroVadModel::IsSpeech` (v5): `current_sample_` advances
 * one 512 shift per window; speech starts only after min-speech
 * continuous windows over threshold; while triggered, anything over
 * the negative hold (0.35 by default) keeps speaking; silence past
 * min-silence ends it. `prob == threshold` falls through to false,
 * exactly like the C++ chain. Pure.
 */
internal class VadTrigger(
  var threshold: Float = SileroVad.THRESHOLD,
  var minSpeechSamples: Int = SileroVad.MIN_SPEECH_SAMPLES,
  var minSilenceSamples: Int = SileroVad.MIN_SILENCE_SAMPLES,
  private val negThreshold: Float = SileroVad.NEG_THRESHOLD,
  private val windowShift: Int = SileroVad.WINDOW_SHIFT
) {
  private var current = 0
  private var tempStart = 0
  private var tempEnd = 0
  private var triggered = false

  fun reset() {
    current = 0
    tempStart = 0
    tempEnd = 0
    triggered = false
  }

  fun isSpeech(prob: Float): Boolean {
    current += windowShift
    if (prob > threshold && tempEnd != 0) {
      tempEnd = 0
    }
    if (prob > threshold && tempStart == 0) {
      tempStart = current
      return false
    }
    if (prob > threshold && tempStart != 0 && !triggered) {
      if (current - tempStart < minSpeechSamples) {
        return false
      }
      triggered = true
      return true
    }
    if (prob < threshold && !triggered) {
      tempStart = 0
      tempEnd = 0
      return false
    }
    val neg = if (negThreshold < 0) {
      maxOf(threshold - 0.15f, 0.01f)
    } else {
      maxOf(negThreshold, 0.01f)
    }
    if (prob > neg && triggered) {
      return true
    }
    if (prob > threshold && !triggered) {
      triggered = true
      return true
    }
    if (prob < threshold && triggered) {
      if (tempEnd == 0) {
        tempEnd = current
      }
      if (current - tempEnd < minSilenceSamples) {
        return true
      }
      tempStart = 0
      tempEnd = 0
      triggered = false
      return false
    }
    return false
  }
}

/**
 * Ports the `last_` accumulation in `AcceptWaveform`: 576-sample
 * windows every 512-sample shift (64 overlap), leftovers kept for
 * the next call (or [pending] at flush). Pure.
 */
internal class VadFramer(
  private val windowSize: Int = SileroVad.WINDOW_SIZE,
  private val windowShift: Int = SileroVad.WINDOW_SHIFT
) {
  private var buf = FloatArray(8192)
  private var n = 0

  fun reset() {
    n = 0
  }

  fun pending(): Int = n

  fun accept(samples: FloatArray): List<FloatArray> {
    if (n + samples.size > buf.size) {
      var capacity = buf.size
      while (capacity < n + samples.size) capacity *= 2
      buf = buf.copyOf(capacity)
    }
    samples.copyInto(buf, n)
    n += samples.size
    val out = mutableListOf<FloatArray>()
    while (n >= windowSize) {
      out.add(buf.copyOfRange(0, windowSize))
      val remaining = n - windowShift
      buf.copyInto(buf, 0, windowShift, windowShift + remaining)
      n = remaining
    }
    return out
  }
}

/**
 * Ports the detector half of `AcceptWaveform`/`Flush`: the pushed
 * buffer is only counted (segments carry sample ranges, never audio —
 * like `vad_segment.py`, which only reads `start`/`len`); speech
 * onset backtracks two windows plus min-speech; silence trims
 * min-silence off the tail and stale silence pops past the same
 * horizon. Pure.
 */
internal class VadSegmenter(
  private val windowSize: Int = SileroVad.WINDOW_SIZE,
  private val windowShift: Int = SileroVad.WINDOW_SHIFT,
  private val minSpeechSamples: Int = SileroVad.MIN_SPEECH_SAMPLES
) {
  private var head = 0L
  private var tail = 0L
  private var start = -1L

  val bufferedSamples: Long get() = tail - head

  fun reset() {
    head = 0L
    tail = 0L
    start = -1L
  }

  fun accept(
    isSpeech: Boolean,
    minSilenceSamples: Int = SileroVad.MIN_SILENCE_SAMPLES
  ): List<SileroVad.RawSegment> {
    tail += windowShift
    if (isSpeech) {
      if (start == -1L) {
        start = maxOf(tail - 2L * windowSize - minSpeechSamples, head)
      }
      return emptyList()
    }
    if (start != -1L) {
      val end = tail - minSilenceSamples
      val seg = if (end > start) listOf(SileroVad.RawSegment(start, end)) else emptyList()
      head += maxOf(0L, end - head)
      start = -1L
      return seg
    }
    val end = tail - 2L * windowSize - minSpeechSamples
    head += maxOf(0L, end - head)
    return emptyList()
  }

  fun flush(remainingSamples: Int): List<SileroVad.RawSegment> {
    if (start == -1L) {
      return emptyList()
    }
    tail += remainingSamples
    if (tail <= start) {
      return emptyList()
    }
    val seg = SileroVad.RawSegment(start, tail)
    head = tail
    start = -1L
    return listOf(seg)
  }
}
