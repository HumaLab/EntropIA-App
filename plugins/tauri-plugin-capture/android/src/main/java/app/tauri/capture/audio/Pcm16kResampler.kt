package app.tauri.capture.audio

import app.tauri.capture.AdtsRecovery
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * T2 S4/S8: deterministic 48 kHz → 16 kHz mono float resampler for interview audio.
 *
 * Interviews are recorded as AAC-LC ADTS 48 kHz mono 128 kbps
 * (RecordingService). Moonshine/VAD consume 16 kHz mono float PCM in bounded
 * chunks, never the whole file in RAM.
 *
 * Design (documented cutoff):
 * - Windowed-sinc low-pass FIR, Hamming window, [NUM_TAPS] taps,
 *   cutoff [CUTOFF_HZ] Hz (-6 dB at cutoff), unity DC gain.
 * - Passband DC–~6.5 kHz is flat within ±0.06 dB (a 1 kHz tone keeps
 *   amplitude ~= 1); stopband from ~8 kHz rejects >= 50 dB, so a 10 kHz
 *   tone (which would alias into the 16 kHz Nyquist band) is attenuated
 *   >= 40 dB as required.
 * - Decimation by [DECIMATION_FACTOR]: output block m consumes input block
 *   m (samples 3m..3m+2); output[m] = sum_i TAPS[i] * x[3m+2-i] with
 *   zero-padding for negative indices. Exact length floor(N/3); a trailing
 *   1–2 input samples (< 0.05 ms) are held as carry and discarded at flush.
 * - Filter tail after the last input is truncated (no extra zero-padded
 *   outputs), so chunked streaming is bit-identical to one-shot.
 * - Other sample rates are rejected with a clear error (no silent
 *   low-quality fallback); multi-channel input is downmixed by averaging.
 *
 * Pure Kotlin, no Android dependencies: fully unit-testable on the JVM.
 * The MediaExtractor/MediaCodec glue lives in [Pcm16kDecoder] and stays thin.
 */
object Pcm16kResampler {
  const val SOURCE_SAMPLE_RATE_HZ = 48_000
  const val TARGET_SAMPLE_RATE_HZ = 16_000
  const val DECIMATION_FACTOR = 3
  const val CUTOFF_HZ = 7_300.0
  const val NUM_TAPS = 120

  /** Deterministic Hamming-windowed sinc prototype, unity DC gain. */
  val TAPS: FloatArray = buildTaps()

  private fun buildTaps(): FloatArray {
    val n = NUM_TAPS
    val middle = (n - 1) / 2.0
    val taps = FloatArray(n)
    for (i in 0 until n) {
      val x = i - middle
      val sinc = if (abs(x) < 1e-9) {
        1.0
      } else {
        val a = 2.0 * PI * CUTOFF_HZ * x / SOURCE_SAMPLE_RATE_HZ
        sin(a) / a
      }
      val proto = (2.0 * CUTOFF_HZ / SOURCE_SAMPLE_RATE_HZ) * sinc
      val window = 0.54 - 0.46 * cos(2.0 * PI * i / (n - 1))
      taps[i] = (proto * window).toFloat()
    }
    return taps
  }

  /** Exact output frames for [inputFrames] mono inputs: floor(N/3). */
  fun outputFrameCount(inputFrames: Int): Int {
    require(inputFrames >= 0) { "inputFrames must be >= 0, got $inputFrames" }
    return inputFrames / DECIMATION_FACTOR
  }

  /** One-shot 48 kHz mono → 16 kHz mono. Bit-identical to streaming. */
  fun resample48kMonoTo16k(input: FloatArray): FloatArray {
    val stream = Streaming48kTo16k()
    val out = stream.process(input)
    stream.flush()
    return out
  }

  /** Averages interleaved [interleaved] ([channels] per frame) to mono. */
  fun downmixToMono(interleaved: FloatArray, channels: Int): FloatArray {
    require(channels >= 1) { "channels must be >= 1, got $channels" }
    if (channels == 1) return interleaved.copyOf()
    require(interleaved.size % channels == 0) {
      "interleaved length ${interleaved.size} is not a multiple of channels $channels"
    }
    val frames = interleaved.size / channels
    val out = FloatArray(frames)
    for (f in 0 until frames) {
      var sum = 0.0f
      val base = f * channels
      for (c in 0 until channels) sum += interleaved[base + c]
      out[f] = sum / channels
    }
    return out
  }

  /**
   * Downmixes interleaved [input] at [sampleRateHz] to 16 kHz mono.
   * Only 48 kHz is accepted; anything else throws [IllegalArgumentException]
   * naming both rates (fail loudly instead of transcribing degraded audio).
   */
  fun resampleTo16kMono(input: FloatArray, sampleRateHz: Int, channels: Int): FloatArray {
    require(channels >= 1) { "channels must be >= 1, got $channels" }
    if (sampleRateHz != SOURCE_SAMPLE_RATE_HZ) {
      throw IllegalArgumentException(
        "Unsupported sample rate $sampleRateHz Hz: interview audio must be " +
          "$SOURCE_SAMPLE_RATE_HZ Hz mono (AAC-LC ADTS 48 kHz); got $sampleRateHz Hz, $channels ch"
      )
    }
    val mono = downmixToMono(input, channels)
    return resample48kMonoTo16k(mono)
  }

  /**
   * Bounded streaming decimator. Keeps only the last [NUM_TAPS]-1 inputs plus
   * at most 2 carry samples, so arbitrarily long interviews resample in
   * constant memory. Concatenated [process] outputs plus [flush] equal the
   * one-shot result exactly for any chunk split.
   */
  class Streaming48kTo16k {
    private var history = FloatArray(NUM_TAPS - 1) // zeros = leading padding
    private val carry = FloatArray(DECIMATION_FACTOR - 1)
    private var carryLen = 0

    fun process(input: FloatArray): FloatArray {
      val total = carryLen + input.size
      val blocks = total / DECIMATION_FACTOR
      if (blocks == 0) {
        for (v in input) {
          carry[carryLen++] = v
        }
        return FloatArray(0)
      }
      val need = blocks * DECIMATION_FACTOR
      val ext = FloatArray(need)
      for (i in 0 until carryLen) ext[i] = carry[i]
      val fromInput = need - carryLen
      input.copyInto(ext, carryLen, 0, fromInput)
      // Remainder (< 3 samples) becomes the new carry.
      var newCarryLen = 0
      for (i in fromInput until input.size) {
        carry[newCarryLen++] = input[i]
      }
      carryLen = newCarryLen

      // work = history prefix + new blocks; block b reads work[H+3b+2-i].
      val h = NUM_TAPS - 1
      val work = FloatArray(h + need)
      history.copyInto(work, 0, 0, h)
      ext.copyInto(work, h, 0, need)
      val out = FloatArray(blocks)
      val taps = TAPS
      for (b in 0 until blocks) {
        val newest = h + 3 * b + 2
        var acc = 0.0
        for (i in 0 until NUM_TAPS) {
          acc += taps[i] * work[newest - i]
        }
        out[b] = acc.toFloat()
      }
      // Keep the last N-1 samples for the next call (bounded).
      val nextHistory = FloatArray(h)
      work.copyInto(nextHistory, 0, work.size - h, work.size)
      history = nextHistory
      return out
    }

    /** Discards a trailing < 3-sample carry; returns empty (no tail outputs). */
    fun flush(): FloatArray {
      carryLen = 0
      return FloatArray(0)
    }

    /** Clears filter history and carry for a fresh stream. */
    fun reset() {
      history = FloatArray(NUM_TAPS - 1)
      carryLen = 0
    }
  }
}

/** Thrown when [isCancelled] fires between chunks. */
class DecodeCancelledException(message: String = "decode cancelled") : Exception(message)

/** Progress math reusing the ADTS frame rule (frames*1024*1000/rate). */
object Pcm16kProgress {
  fun totalMs(totalFrames: Long, sampleRateHz: Int): Long =
    AdtsRecovery.framesDurationMs(totalFrames, sampleRateHz)

  fun decodedMs(decodedFrames: Long, sampleRateHz: Int): Long =
    AdtsRecovery.framesDurationMs(decodedFrames, sampleRateHz)
}

/**
 * Emits 16 kHz mono PCM in bounded blocks, checking cancellation between
 * blocks. Pure and JVM-testable; [Pcm16kDecoder] feeds it on-device.
 */
object Pcm16kChunker {
  /** One second at 16 kHz: well under "a few seconds" per chunk. */
  const val CHUNK_OUTPUT_FRAMES = 16_000

  fun emitInChunks(
    pcm16k: FloatArray,
    chunkFrames: Int = CHUNK_OUTPUT_FRAMES,
    isCancelled: () -> Boolean,
    onChunk: (FloatArray) -> Unit
  ) {
    require(chunkFrames > 0) { "chunkFrames must be > 0, got $chunkFrames" }
    var offset = 0
    while (offset < pcm16k.size) {
      if (isCancelled()) throw DecodeCancelledException()
      val end = minOf(offset + chunkFrames, pcm16k.size)
      onChunk(pcm16k.copyOfRange(offset, end))
      offset = end
    }
  }
}
