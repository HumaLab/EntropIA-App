package app.tauri.capture.ml.diar

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * T3 S4: WeSpeaker ResNet34 feature pipeline, ported from sherpa-onnx
 * v2.0.3 (`features.cc` with kaldi-native-fbank `OnlineFbank`, dither 0,
 * and `SpeakerEmbeddingExtractorGeneralImpl` with
 * `feature_normalize_type=global-mean`).
 *
 * - 16 kHz input, 25 ms frames every 10 ms, snip_edges=false
 *   (frame count = (n + 80) / 160, first frame centered at sample 0
 *   with reflection at the edges, exactly like `ExtractWindow`).
 * - Remove DC offset, preemphasis 0.97, povey window, 512-point FFT,
 *   raw power spectrum (no 1/N scaling), 80 mel bins from 20 Hz to
 *   7600 Hz (HTK mel scale), log with floor eps.
 * - sherpa feeds the extractor with `normalize_samples=false`, i.e.
 *   samples scaled by 32768; the global-mean CMN cancels the scale,
 *   but the scaling is replicated so pre-CMN frames match bit-close.
 * - `normalizedFrames` subtracts the per-bin mean over all frames
 *   (`m.rowwise() - m.colwise().mean()`).
 *
 * Pure Kotlin, no ORT, deterministic. Never throws for finite input.
 */
object DiarFbank {

  const val SAMPLE_RATE = 16000
  const val FRAME_SHIFT = 160
  const val FRAME_LENGTH = 400
  const val PADDED_SIZE = 512
  const val MEL_BINS = 80
  const val LOW_FREQ = 20.0f
  const val HIGH_FREQ = 7600.0f
  const val INPUT_SCALE = 32768.0f
  const val PREEMPH_COEFF = 0.97f

  /** kaldi-native-fbank log floor: log(max(e, FLT_EPSILON)). */
  const val LOG_FLOOR_EPS = 1.1920929e-7f

  /**
   * Number of frames for [numSamples] input samples with
   * snip_edges=false after InputFinished (flush):
   * `(numSamples + frameShift/2) / frameShift`.
   */
  fun frameCount(numSamples: Int): Int {
    if (numSamples <= 0) return 0
    return (numSamples + FRAME_SHIFT / 2) / FRAME_SHIFT
  }

  /** Log-mel frames (no CMN), one [MEL_BINS] row per frame. */
  fun frames(samples: FloatArray): Array<FloatArray> {
    val n = frameCount(samples.size)
    if (n == 0) return arrayOf()
    val scaled = FloatArray(samples.size) { samples[it] * INPUT_SCALE }
    return Array(n) { f -> computeFrame(scaled, f * FRAME_SHIFT + FRAME_SHIFT / 2 - FRAME_LENGTH / 2) }
  }

  /** Log-mel frames with sherpa's global-mean normalization applied. */
  fun normalizedFrames(samples: FloatArray): Array<FloatArray> {
    return subtractGlobalMean(frames(samples))
  }

  /**
   * Subtracts the per-bin mean over all frames (sherpa `global-mean`).
   * Returns a new matrix; empty input yields empty output.
   */
  fun subtractGlobalMean(m: Array<FloatArray>): Array<FloatArray> {
    if (m.isEmpty()) return m
    val cols = m[0].size
    val means = FloatArray(cols)
    for (row in m) {
      for (c in 0 until cols) means[c] += row[c]
    }
    for (c in 0 until cols) means[c] /= m.size
    return Array(m.size) { r -> FloatArray(cols) { c -> m[r][c] - means[c] } }
  }

  private val window: FloatArray by lazy {
    val a = 2.0 * PI / (FRAME_LENGTH - 1)
    FloatArray(FRAME_LENGTH) { i ->
      (0.5 - 0.5 * cos(a * i)).pow(0.85).toFloat()
    }
  }

  private val mel: MelBanks by lazy { MelBanks() }

  private fun computeFrame(wave: FloatArray, startSample: Int): FloatArray {
    val dim = wave.size
    val frame = FloatArray(FRAME_LENGTH) { s ->
      var idx = s + startSample
      while (idx < 0 || idx >= dim) {
        idx = if (idx < 0) -idx - 1 else 2 * dim - 1 - idx
      }
      wave[idx]
    }
    // Remove DC offset (float accumulation like kaldi).
    var sum = 0.0f
    for (v in frame) sum += v
    val mean = sum / FRAME_LENGTH
    for (i in frame.indices) frame[i] -= mean
    // Preemphasis.
    for (i in FRAME_LENGTH - 1 downTo 1) frame[i] -= PREEMPH_COEFF * frame[i - 1]
    frame[0] -= PREEMPH_COEFF * frame[0]
    for (i in frame.indices) frame[i] *= window[i]
    // Power spectrum via an unnormalized 512-point real FFT
    // (kiss_fftr forward has no 1/N scaling).
    val padded = DoubleArray(PADDED_SIZE) {
      if (it < FRAME_LENGTH) frame[it].toDouble() else 0.0
    }
    val power = fftPower(padded)
    val out = FloatArray(MEL_BINS)
    mel.compute(power, out)
    for (i in out.indices) {
      out[i] = ln(maxOf(out[i], LOG_FLOOR_EPS)).toFloat()
    }
    return out
  }

  /** Triangular HTK-mel filter bank for the fixed WeSpeaker config. */
  private class MelBanks {
    val offsets: IntArray
    val weights: Array<FloatArray>

    init {
      val fftBinWidth = SAMPLE_RATE.toFloat() / PADDED_SIZE
      val melLow = melScale(LOW_FREQ)
      val melHigh = melScale(HIGH_FREQ)
      val delta = (melHigh - melLow) / (MEL_BINS + 1)
      val offs = IntArray(MEL_BINS)
      val ws = Array(MEL_BINS) { FloatArray(0) }
      for (bin in 0 until MEL_BINS) {
        val left = melLow + bin * delta
        val center = melLow + (bin + 1) * delta
        val right = melLow + (bin + 2) * delta
        var first = -1
        var last = -1
        val row = FloatArray(PADDED_SIZE / 2)
        for (i in 0 until PADDED_SIZE / 2) {
          val mel = melScale(fftBinWidth * i)
          if (mel > left && mel < right) {
            row[i] = if (mel <= center) {
              (mel - left) / (center - left)
            } else {
              (right - mel) / (right - center)
            }
            if (first < 0) first = i
            last = i
          }
        }
        if (first < 0) {
          // No FFT bin in this triangle (cannot happen for 80 bins
          // between 20 Hz and 7600 Hz): all-zero filter like kaldi.
          offs[bin] = 0
          ws[bin] = FloatArray(0)
        } else {
          offs[bin] = first
          ws[bin] = row.copyOfRange(first, last + 1)
        }
      }
      offsets = offs
      weights = ws
    }

    fun compute(power: DoubleArray, out: FloatArray) {
      for (bin in 0 until MEL_BINS) {
        val w = weights[bin]
        val off = offsets[bin]
        var energy = 0.0
        for (k in w.indices) energy += w[k] * power[off + k]
        out[bin] = energy.toFloat()
      }
    }
  }

  private fun melScale(freq: Float): Float {
    return 1127.0f * ln(1.0f + freq / 700.0f)
  }

  /**
   * Unnormalized in-place radix-2 FFT power spectrum: returns
   * `|X[k]|^2` for k = 0..256 from 512 real samples.
   */
  private fun fftPower(x: DoubleArray): DoubleArray {
    val n = PADDED_SIZE
    val re = x.copyOf()
    val im = DoubleArray(n)
    var j = 0
    for (i in 1 until n) {
      var bit = n shr 1
      while (j and bit != 0) {
        j = j xor bit
        bit = bit shr 1
      }
      j = j xor bit
      if (i < j) {
        val t = re[i]
        re[i] = re[j]
        re[j] = t
      }
    }
    var len = 2
    while (len <= n) {
      val ang = -2.0 * PI / len
      val wr = cos(ang)
      val wi = sin(ang)
      var i = 0
      while (i < n) {
        var cwr = 1.0
        var cwi = 0.0
        for (k in 0 until len / 2) {
          val vr = re[i + k + len / 2] * cwr - im[i + k + len / 2] * cwi
          val vi = re[i + k + len / 2] * cwi + im[i + k + len / 2] * cwr
          val ur = re[i + k]
          val ui = im[i + k]
          re[i + k] = ur + vr
          im[i + k] = ui + vi
          re[i + k + len / 2] = ur - vr
          im[i + k + len / 2] = ui - vi
          val nwr = cwr * wr - cwi * wi
          cwi = cwr * wi + cwi * wr
          cwr = nwr
        }
        i += len
      }
      len = len shl 1
    }
    return DoubleArray(n / 2 + 1) { k -> re[k] * re[k] + im[k] * im[k] }
  }
}
