package app.tauri.capture.ml

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * T12 B S5/S9: curvature gate (pure Kotlin, JVM-testable, no Android).
 *
 * Advisory ONLY: it feeds the «Página curva detectada» suggestion chip
 * and the manual «Aplanar página» toggle in Advanced mode, never an
 * automatic dewarp (precision ~0.5 — handwriting wander fires the fan —
 * so S6 demands an explicit user tap with a before/after preview).
 *
 * Decision rule (ports `scripts/uvdoc/gate.py::gate_score`, same
 * recommended operating point): curved when the line support reaches
 * [MIN_LINES] lines AND (the line-direction fan [Metrics.angvar]
 * reaches [T_ANG] OR the mirror tilt [Metrics.tilt] reaches [T_TILT]).
 * A zero [Metrics.coverage] abstains (flat, do nothing).
 *
 * The evaluation-grade line metrics live in `scripts/uvdoc/lines.py`
 * (adaptive threshold + morphology + Theil-Sen centerlines, OpenCV);
 * [pageMetricsLite] is a lightweight projection-profile proxy for the
 * on-device suggestion chip only — same output shape and thresholds,
 * documented approximation, never a quality claim.
 */
object UvDocGate {

  /** Recommended operating point (`results.md` §4.1, recall-leaning). */
  const val T_ANG = 0.005
  const val T_TILT = 0.1

  /** Minimum text lines for the signal (fewer abstains, like Python). */
  const val MIN_LINES = 5

  /** Long edge of the proxy measure (px, cheaper than the 800 px eval). */
  const val MEASURE_LONG_EDGE = 400

  /** Page metrics in `scripts/uvdoc/lines.py` shape (score reads cover/angvar/tilt). */
  data class Metrics(
    val bow: Double,
    val angvar: Double,
    val tilt: Double,
    val kink: Double,
    val coverage: Double,
    val nlines: Int,
    val hcv: Double
  ) {
    companion object {
      val ZERO = Metrics(0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0)
    }
  }

  /**
   * Scalar curvature score (ports `gate_score`): 1.0 = curved enough to
   * suggest, 0.0 = flat/do nothing. Needs [MIN_LINES] lines of support
   * (coverage 0 abstains) and either a scattered line-direction fan or
   * a systematic mirror tilt across the page thirds.
   */
  fun score(m: Metrics, tAng: Double = T_ANG, tTilt: Double = T_TILT): Double {
    if (m.coverage <= 0.0) return 0.0
    if (m.nlines < MIN_LINES) return 0.0
    if (m.angvar >= tAng) return 1.0
    if (abs(m.tilt) >= tTilt) return 1.0
    return 0.0
  }

  /** True when the score suggests flattening (manual confirm follows). */
  fun isCurved(m: Metrics, tAng: Double = T_ANG, tTilt: Double = T_TILT): Boolean =
    score(m, tAng, tTilt) >= 1.0

  /**
   * Lightweight page metrics for the suggestion chip (projection
   * profiles, no OpenCV): the best shear angle per horizontal band
   * (fan) and per page third (mirror tilt), plus a row-group line
   * count. Returns [Metrics.ZERO] on garbage; never throws.
   *
   * Approximation notes: [bow]/[kink]/[hcv] stay 0 (the proxy does not
   * estimate them and the score never reads them); [coverage] is 1.0
   * with enough lines, else 0.0 (abstain).
   */
  fun pageMetricsLite(argb: IntArray, w: Int, h: Int): Metrics {
    return try {
      if (w <= 0 || h <= 0 || argb.size < w * h) return Metrics.ZERO
      val (small, sw, sh) = downscale(argb, w, h, MEASURE_LONG_EDGE)
      if (sw < 24 || sh < 24) return Metrics.ZERO
      val ink = BooleanArray(sw * sh)
      var anyInk = false
      for (i in ink.indices) {
        val px = small[i]
        val r = (px shr 16) and 0xFF
        val g = (px shr 8) and 0xFF
        val b = px and 0xFF
        val luma = (r * 299 + g * 587 + b * 114) / 1000
        val dark = luma < 128
        ink[i] = dark
        if (dark) anyInk = true
      }
      if (!anyInk) return Metrics.ZERO
      val bands = 6
      val bandAngles = DoubleArray(bands)
      for (bb in 0 until bands) {
        val y0 = (bb * sh) / bands
        val y1 = ((bb + 1) * sh) / bands
        bandAngles[bb] = bestAngle(ink, sw, sh, 0, sw, y0, y1)
      }
      var re = 0.0
      var im = 0.0
      for (a in bandAngles) {
        re += cos(2.0 * a)
        im += sin(2.0 * a)
      }
      re /= bands
      im /= bands
      val angvar = 1.0 - kotlin.math.sqrt(re * re + im * im)
      val leftAngle = bestAngle(ink, sw, sh, 0, sw / 3, 0, sh)
      val rightAngle = bestAngle(ink, sw, sh, (2 * sw) / 3, sw, 0, sh)
      val tilt = rightAngle - leftAngle
      val nlines = countLines(ink, sw, sh)
      Metrics(
        bow = 0.0,
        angvar = angvar,
        tilt = tilt,
        kink = 0.0,
        coverage = if (nlines >= MIN_LINES) 1.0 else 0.0,
        nlines = nlines,
        hcv = 0.0
      )
    } catch (_: Exception) {
      Metrics.ZERO
    }
  }

  /** Best shear angle (radians from horizontal) over a region. */
  internal fun bestAngle(
    ink: BooleanArray,
    sw: Int,
    sh: Int,
    x0: Int,
    x1: Int,
    y0: Int,
    y1: Int
  ): Double {
    val cx = (x0 + x1) / 2.0
    val cy = (y0 + y1) / 2.0
    var bestShear = 0.0
    var bestVar = -1.0
    var s = -0.2
    while (s <= 0.200001) {
      var sum = 0.0
      var sumSq = 0.0
      var n = 0
      for (y in y0 until y1) {
        val shift = (s * (y - cy)).roundToInt()
        var count = 0
        for (x in x0 until x1) {
          val xs = x + shift
          if (xs in x0 until x1 && ink[y * sw + xs]) count++
        }
        val v = count.toDouble()
        sum += v
        sumSq += v * v
        n++
      }
      if (n > 0) {
        val mean = sum / n
        val variance = sumSq / n - mean * mean
        if (variance > bestVar) {
          bestVar = variance
          bestShear = s
        }
      }
      s += 0.02
    }
    return atan(bestShear)
  }

  /** Row-group line count (adjacent inked rows merge into one line). */
  internal fun countLines(ink: BooleanArray, sw: Int, sh: Int): Int {
    val x0 = sw / 10
    val x1 = sw - sw / 10
    var groups = 0
    var inLine = false
    for (y in 0 until sh) {
      var dark = 0
      for (x in x0 until x1) if (ink[y * sw + x]) dark++
      val rowInk = dark.toDouble() / (x1 - x0).coerceAtLeast(1) > 0.03
      if (rowInk && !inLine) {
        groups++
        inLine = true
      } else if (!rowInk) {
        inLine = false
      }
    }
    return groups
  }

  /** Nearest-neighbor downscale to [longEdge] (kept, never upscaled). */
  internal fun downscale(argb: IntArray, w: Int, h: Int, longEdge: Int): Triple<IntArray, Int, Int> {
    val longest = maxOf(w, h)
    if (longest <= longEdge) return Triple(argb.copyOf(w * h), w, h)
    val scale = longEdge.toDouble() / longest
    val dw = maxOf(1, (w * scale).roundToInt())
    val dh = maxOf(1, (h * scale).roundToInt())
    val out = IntArray(dw * dh)
    for (y in 0 until dh) {
      val sy = ((y / scale).toInt()).coerceIn(0, h - 1)
      for (x in 0 until dw) {
        val sx = ((x / scale).toInt()).coerceIn(0, w - 1)
        out[y * dw + x] = argb[sy * w + sx]
      }
    }
    return Triple(out, dw, dh)
  }
}
