package app.tauri.capture

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Automatic capture correction (R9 S9): perspective + crop, deskew and
 * margin trim, computed AFTER capture in a background job.
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major) so it stays JVM-testable
 * with synthetic images; the Bitmap/EXIF decode lives in `CapturePlugin`
 * (same downscale + baked orientation as `ImageEdit`). The plugin calls
 * [correct] off the main thread and the TS side applies the returned
 * params through the SAME path as the editor autosave (`edit_photo`
 * from the ORIGINAL + `addEdited`/`registerFile` + `setEditState`), so
 * the editor opens with those params and «Restablecer» undoes them.
 *
 * Never rotates 90°/180° and never applies filters: only a quad (when
 * the page is found with HIGH confidence), a small straightening angle
 * and a margin crop. Anything uncertain yields no correction (the
 * original stays, the UI shows nothing).
 *
 * Thresholds (why these values):
 * - [QUAD_MIN_CONFIDENCE] = 0.60, double the suggestion floor (0.30):
 *   only a page with strong 4-sided edge support auto-applies; anything
 *   weaker keeps the original and the user fixes it by hand.
 * - Area 20-90 %: rejects tiny false quads and near-full-frame shots
 *   (with [IDENTITY_MARGIN] = 3 % there is nothing to correct).
 * - [DESKEW_MIN_PEAK_RATIO] = 1.25 peak/median: clean text pages exceed
 *   it by orders of magnitude (rows collapse into a few bins); uniform
 *   noise stays near 1.0-1.1, so only a sharp peak fires.
 * - |angle| >= 0.5°: below one sweep step a correction is noise.
 * - [TRIM_MAX_FRACTION] = 8 % per side, only while the band is clearly
 *   darker (2x the paper dark-rate) or noisier than the paper (luma gap
 *   >= 25/255): shadows and paper tone never trim, a dark table does.
 */
object AutoCorrect {
  /** High gate for auto-apply (the suggestion floor is 0.30). */
  const val QUAD_MIN_CONFIDENCE = 0.60

  /** Accepted quad area as a fraction of the image. */
  const val QUAD_MIN_AREA = 0.20
  const val QUAD_MAX_AREA = 0.90

  /** Near-identity full frame: every corner within 3 % of its frame corner. */
  const val IDENTITY_MARGIN = 0.03

  /** Deskew sweep range, step and sharpness gate (projection profiles). */
  const val DESKEW_MAX_DEGREES = 15.0
  const val DESKEW_STEP_DEGREES = 0.5
  const val DESKEW_MIN_PEAK_RATIO = 1.25
  const val DESKEW_MIN_DEGREES = 0.5

  /** Long edge of the warped image the deskew/trim measure on (px). */
  const val MEASURE_LONG_EDGE = 800

  /**
   * R9 field diagnosis: one-line summary of an auto-correct decision,
   * logged with tag `EntropiaAutoCorrect` (see `CapturePlugin`). Pure
   * and JVM-tested: `apply` when the result would change the output
   * (quad, non-zero trim or |skew| >= 0.5°), else `none`, always with
   * the confidence, the quad presence, the skew and the trim bands.
   */
  fun describe(result: Result): String {
    val decision = if (
      result.quad != null || isSignificantTrim(result.trim) ||
        kotlin.math.abs(result.straightenDegrees) >= DESKEW_MIN_DEGREES
    ) "apply" else "none"
    val quad = if (result.quad != null) "4pts" else "null"
    val t = result.trim
    return "decision=$decision confidence=${result.confidence} " +
      "quad=$quad skew=${result.straightenDegrees} " +
      "trim=left=${t.left},top=${t.top},right=${t.right},bottom=${t.bottom}"
  }

  /** Margin trim cap per side (fraction of the warped image). */
  const val TRIM_MAX_FRACTION = 0.08

  /**
   * R9b: true when the trim removes enough to matter. Sub-percent
   * slivers are measurement noise: they must not mark the page
   * «Corregida automáticamente» nor write an edited file. The gate is
   * on the removed area: 1 - (1-l-r) * (1-t-b) >= 2 %.
   */
  const val TRIM_MIN_SIGNIFICANT_AREA = 0.02

  /** A band trims while its dark-rate is at least this multiple of the paper's. */
  const val TRIM_DARK_RATE_FACTOR = 2.0

  /** ...or while the paper-to-band mean luma gap reaches this (0-255). */
  const val TRIM_MIN_LUMA_GAP = 25.0

  /**
   * R9b: a trim band must average below this luma to count as
   * background. Shadowed paper (~140) is darker than lit paper but is
   * still content: trimming it eats margins and text edges.
   */
  const val TRIM_BG_MAX_LUMA = 120.0

  /**
   * R9b: a trim band carrying text (ink dark fraction in this range) is
   * never trimmed, even when dark overall. Deep-shadowed text would
   * otherwise be cropped away.
   */
  const val TRIM_TEXT_MIN_DARK = 0.02
  const val TRIM_TEXT_MAX_DARK = 0.60

  /** Fixed dark threshold for the trim (table vs paper, not Otsu). */
  const val TRIM_DARK_LUMA = 128

  /** Trim fractions of the measured (warped, or original) image. */  data class CropFractions(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double
  ) {
    fun isZero(): Boolean =
      left == 0.0 && top == 0.0 && right == 0.0 && bottom == 0.0

    companion object {
      val ZERO = CropFractions(0.0, 0.0, 0.0, 0.0)
    }
  }

  /** Nearest-neighbor perspective warp of a quad into an upright image. */
  data class Warped(val pixels: IntArray, val width: Int, val height: Int)

  /**
   * Full auto-correct decision: the accepted high-confidence quad (or
   * null), the straightening correction in `edit_photo` degrees (0 when
   * the peak is not sharp or below half a degree), the margin trim in
   * the ORIGINAL frame (zero when a quad was accepted: the trim folds
   * into it via [EditMath.insetQuad]), and the detector confidence.
   */
  data class Result(
    val quad: List<EditMath.NPoint>?,
    val straightenDegrees: Double,
    val trim: CropFractions,
    val confidence: Double
  )

  fun correct(pixels: IntArray, w: Int, h: Int): Result {
    if (w <= 0 || h <= 0 || pixels.size < w * h) {
      return Result(null, 0.0, CropFractions.ZERO, 0.0)
    }
    try {
      // R9b: the paper-region detector runs first (photometry survives
      // cluttered desks where Hough lines drown); CornerDetect stays as
      // the fallback for clean high-contrast scans.
      val paper = try {
        PaperRegion.detect(pixels, w, h)
      } catch (_: Exception) {
        null
      }
      val paperQuad = paper?.takeIf { acceptQuad(it) }?.quad
      val paperConfidence = paper?.confidence ?: 0.0
      val suggest = if (paperQuad != null) {
        paper
      } else {
        try {
          CornerDetect.suggest(pixels, w, h)
        } catch (_: Exception) {
          null
        }
      }
      val accepted = if (paperQuad != null) {
        paper
      } else {
        suggest?.takeIf { acceptQuad(it) }
      }
      val quad = accepted?.quad
      val confidence = accepted?.confidence ?: 0.0
      // R9b S9c: the trim measures the WARPED page and only exists when
      // a quad was accepted. Without a quad there is no warp to measure
      // on, so a standalone trim is never emitted (it was the bogus 8 %
      // symmetric crop of the field report).
      val warped = if (quad != null) warpQuad(pixels, w, h, quad) else null
      if (quad != null && warped == null) {
        // The quad failed to warp: report the quad alone rather than a
        // trim measured on the unwarped frame.
        return Result(quad, 0.0, CropFractions.ZERO, confidence)
      }
      val mw = warped?.width ?: w
      val mh = warped?.height ?: h
      val mp = warped?.pixels ?: pixels
      if (interrupted()) return Result(null, 0.0, CropFractions.ZERO, 0.0)
      // R9b S9b: with a quad accepted the skew is read on the warped
      // page; without one the straight frame has nothing to deskew
      // beyond the sharp-peak gate inside estimateSkew.
      val skew = estimateSkew(mp, mw, mh)
      var trim = if (quad != null && warped != null) estimateTrim(mp, mw, mh) else CropFractions.ZERO
      // R9b: a trim pinned at the cap on 3+ sides is a measurement
      // failure (dark desk on every side), never a correction.
      if (!trim.isZero() && sidesAtCap(trim) >= 3) trim = CropFractions.ZERO
      // R9b: sub-percent slivers are noise, not a correction.
      if (!trim.isZero() && !isSignificantTrim(trim)) trim = CropFractions.ZERO
      // R9b S9c «not eat text»: a trim band carrying ink stays. The
      // mean gate above already spares shadowed paper; this veto keeps
      // deep-shadowed text from being cropped away.
      if (!trim.isZero() && quad != null && warped != null) trim = vetoTextBands(mp, mw, mh, trim)
      if (quad != null && !trim.isZero()) {
        // ImageEdit applies quad OR crop (quad wins), so the trim folds
        // into the quad corners; the result carries a quad only.
        val folded = try {
          EditMath.insetQuad(quad, trim.left, trim.top, trim.right, trim.bottom)
        } catch (_: Exception) {
          quad
        }
        val valid = if (EditMath.isValidQuad(folded)) folded else quad
        return Result(valid, skew, CropFractions.ZERO, if (paperQuad != null) paperConfidence else confidence)
      }
      // R9b S9d: a result with only tiny or no corrections is none: no
      // chip, no edited file. Zero anything below the significance gates
      // so describe() and the TS side agree.
      val tinySkew = if (abs(skew) < DESKEW_MIN_DEGREES) 0.0 else skew
      if (quad == null && trim.isZero() && tinySkew == 0.0) {
        return Result(null, 0.0, CropFractions.ZERO, confidence)
      }
      return Result(quad, tinySkew, trim, if (paperQuad != null) paperConfidence else confidence)
    } catch (_: Exception) {
      return Result(null, 0.0, CropFractions.ZERO, 0.0)
    }
  }

  /**
   * S9a high gate over a [CornerDetect] suggestion: confidence >= 0.6,
   * area 20-90 %, convex with sane angles (re-checked in normalized
   * space), and not a near-identity full frame.
   */
  fun acceptQuad(result: CornerDetect.SuggestResult): Boolean {
    if (!result.confidence.isFinite() || result.confidence < QUAD_MIN_CONFIDENCE) return false
    val quad = result.quad
    if (!EditMath.isValidQuad(quad)) return false
    val area = EditMath.quadArea(quad)
    if (!area.isFinite() || area < QUAD_MIN_AREA || area > QUAD_MAX_AREA) return false
    // isConvex/anglesSane scale normalized corners by (w, h): any square
    // size keeps the proportions, so the check is scale-free.
    if (!CornerDetect.isConvex(quad, 1000, 1000)) return false
    if (!CornerDetect.anglesSane(quad, 1000, 1000)) return false
    if (isNearFullFrame(quad)) return false
    return true
  }

  /** True when the quad is the whole frame within [IDENTITY_MARGIN]. */
  fun isNearFullFrame(quad: List<EditMath.NPoint>): Boolean {
    if (quad.size != 4) return true
    val refX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
    val refY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
    for (i in 0 until 4) {
      if (abs(quad[i].x - refX[i]) > IDENTITY_MARGIN) return false
      if (abs(quad[i].y - refY[i]) > IDENTITY_MARGIN) return false
    }
    return true
  }

  /**
   * R9b: how many trim sides sit at the measurement cap. Three or four
   * sides pinned at 8 % means the bands never found clean paper (dark
   * desk all around), so the trim is a measurement failure, not a fix.
   */
  fun sidesAtCap(trim: CropFractions): Int {
    var n = 0
    if (trim.left >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.top >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.right >= TRIM_MAX_FRACTION - 1e-9) n++
    if (trim.bottom >= TRIM_MAX_FRACTION - 1e-9) n++
    return n
  }

  /**
   * R9b: true when the trim removes at least [TRIM_MIN_SIGNIFICANT_AREA]
   * of the frame. Anything smaller is noise and reports as no correction.
   */
  fun isSignificantTrim(trim: CropFractions): Boolean {
    if (trim.isZero()) return false
    if (trim.left < 0.0 || trim.top < 0.0 || trim.right < 0.0 || trim.bottom < 0.0) return false
    val keptW = 1.0 - trim.left - trim.right
    val keptH = 1.0 - trim.top - trim.bottom
    if (keptW <= 0.0 || keptH <= 0.0) return true
    return (1.0 - keptW * keptH) >= TRIM_MIN_SIGNIFICANT_AREA
  }

  /**
   * S9b deskew: binarize (Otsu), then sweep -15...+15° in 0.5° steps
   * maximizing the horizontal projection-profile variance over the dark
   * (text) pixels. Returns the CORRECTION to apply as `straightenDegrees`
   * (opposite sign of the detected tilt), or 0 when the peak is not
   * sharp ([DESKEW_MIN_PEAK_RATIO] over the median), below half a degree,
   * or the image has no usable text mass.
   */
  fun estimateSkew(pixels: IntArray, w: Int, h: Int): Double {
    if (w < 40 || h < 40 || pixels.size < w * h) return 0.0
    try {
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      val thresh = otsuThreshold(gray)
      val stride = maxOf(1, (w * h) / 150_000)
      val xs = mutableListOf<Int>()
      val ys = mutableListOf<Int>()
      var i = 0
      var dark = 0
      var total = 0
      while (i < w * h) {
        total++
        if (gray[i] <= thresh) {
          dark++
          xs.add(i % w)
          ys.add(i / w)
        }
        i += stride
      }
      if (total == 0) return 0.0
      val frac = dark.toDouble() / total
      // Blank (no text) or solid (no paper): no profile to read.
      if (frac < 0.005 || frac > 0.6) return 0.0
      if (xs.isEmpty()) return 0.0
      val lo = -w
      val hi = h + w
      val bins = hi - lo
      if (bins <= 0) return 0.0
      val steps = (2 * DESKEW_MAX_DEGREES / DESKEW_STEP_DEGREES).toInt() + 1
      val vars = DoubleArray(steps)
      for (s in 0 until steps) {
        if (interrupted()) return 0.0
        val deg = -DESKEW_MAX_DEGREES + s * DESKEW_STEP_DEGREES
        val rad = Math.toRadians(deg)
        val c = cos(rad)
        val sn = sin(rad)
        val hist = IntArray(bins)
        for (k in xs.indices) {
          val yp = (ys[k] * c - xs[k] * sn).toInt() - lo
          if (yp in 0 until bins) hist[yp]++
        }
        vars[s] = variance(hist)
      }
      var best = 0
      for (s in 1 until steps) if (vars[s] > vars[best]) best = s
      val sorted = vars.sorted()
      val median = sorted[sorted.size / 2]
      if (!(median > 0.0) || vars[best] < DESKEW_MIN_PEAK_RATIO * median) return 0.0
      val bestDeg = -DESKEW_MAX_DEGREES + best * DESKEW_STEP_DEGREES
      if (abs(bestDeg) < DESKEW_MIN_DEGREES) return 0.0
      // The sweep finds the tilt; the correction straightens it back.
      return -bestDeg
    } catch (_: Exception) {
      return 0.0
    }
  }

  /**
   * S9c margin trim: projection profiles on the (warped) image. Each side
   * trims while its outermost 1 % slices are clearly darker/noisier than
   * the paper (dark-rate >= [TRIM_DARK_RATE_FACTOR]x the interior, or
   * mean luma gap >= [TRIM_MIN_LUMA_GAP]), stopping at the first clean
   * slice and capped at [TRIM_MAX_FRACTION] per side.
   */
  fun estimateTrim(pixels: IntArray, w: Int, h: Int): CropFractions {
    if (w < 40 || h < 40 || pixels.size < w * h) return CropFractions.ZERO
    try {
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      fun lumaAt(x: Int, y: Int): Int = gray[y * w + x]
      // Paper reference: the central half of the image.
      var sum = 0L
      var dark = 0
      var n = 0
      for (y in h / 4 until (3 * h / 4)) {
        for (x in w / 4 until (3 * w / 4)) {
          val v = lumaAt(x, y)
          sum += v
          if (v <= TRIM_DARK_LUMA) dark++
          n++
        }
      }
      if (n == 0) return CropFractions.ZERO
      val interiorMean = sum.toDouble() / n
      val interiorDark = dark.toDouble() / n
      // Mostly dark inside: paper and table are indistinguishable.
      if (interiorMean < TRIM_DARK_LUMA || interiorDark > 0.5) return CropFractions.ZERO
      val rateFloor = maxOf(TRIM_DARK_RATE_FACTOR * maxOf(interiorDark, 0.01), interiorDark + 0.03)
      fun sliceStats(x0: Int, y0: Int, x1: Int, y1: Int): Pair<Double, Double> {
        var s = 0L
        var d = 0
        var c = 0
        for (y in y0 until y1) {
          for (x in x0 until x1) {
            val v = lumaAt(x, y)
            s += v
            if (v <= TRIM_DARK_LUMA) d++
            c++
          }
        }
        if (c == 0) return Pair(0.0, 255.0)
        return Pair(d.toDouble() / c, s.toDouble() / c)
      }
      // One side scan over an explicit window. A dark band on one side
      // pollutes the full-length slices of the perpendicular sides
      // (its corner rows/columns raise their dark-rate), so the caller
      // scans left/right first, then top/bottom inside the remaining
      // width, then left/right again inside the remaining height.
      fun sideTrim(side: Int, x0: Int, y0: Int, x1: Int, y1: Int): Double {
        // side: 0 left, 1 top, 2 right, 3 bottom.
        val steps = (TRIM_MAX_FRACTION * 100).toInt()
        val fullW = x1 - x0
        val fullH = y1 - y0
        if (fullW <= 0 || fullH <= 0) return 0.0
        for (k in 1..steps) {
          val (sx0, sy0, sx1, sy1) = when (side) {
            0 -> Quadruple(x0 + (k - 1) * fullW / 100, y0, x0 + k * fullW / 100, y1)
            1 -> Quadruple(x0, y0 + (k - 1) * fullH / 100, x1, y0 + k * fullH / 100)
            2 -> Quadruple(x1 - k * fullW / 100, y0, x1 - (k - 1) * fullW / 100, y1)
            else -> Quadruple(x0, y1 - k * fullH / 100, x1, y1 - (k - 1) * fullH / 100)
          }
          val (rate, mean) = sliceStats(sx0, sy0, sx1, sy1)
          // R9b: the band must be background-dark, not just darker than
          // paper. Shadowed paper margins (luma ~140) used to trim and
          // eat into the text; only true background (mean < 120) trims.
          // A text-bearing band is vetoed separately in [correct].
          val clearlyDarker = (rate >= rateFloor || (interiorMean - mean) >= TRIM_MIN_LUMA_GAP) &&
            mean < TRIM_BG_MAX_LUMA
          if (!clearlyDarker) return (k - 1) / 100.0
        }
        return TRIM_MAX_FRACTION
      }
      var left = sideTrim(0, 0, 0, w, h)
      var right = sideTrim(2, 0, 0, w, h)
      val lx = (left * w).roundToInt()
      val rx = w - (right * w).roundToInt()
      val top = sideTrim(1, lx, 0, rx, h)
      val bottom = sideTrim(3, lx, 0, rx, h)
      val ty = (top * h).roundToInt()
      val by = h - (bottom * h).roundToInt()
      left = sideTrim(0, 0, ty, w, by)
      right = sideTrim(2, 0, ty, w, by)
      return CropFractions(left = left, top = top, right = right, bottom = bottom)
    } catch (_: Exception) {
      return CropFractions.ZERO
    }
  }

  /**
   * R9b S9c: zero the trim sides whose warped band carries text (ink
   * dark fraction in [TRIM_TEXT_MIN_DARK, TRIM_TEXT_MAX_DARK]). Uniform
   * dark (background) still trims; text never does.
   */
  fun vetoTextBands(pixels: IntArray, w: Int, h: Int, trim: CropFractions): CropFractions {
    if (trim.isZero()) return trim
    if (w < 8 || h < 8 || pixels.size < w * h) return trim
    try {
      val gray = CornerDetect.toGrayscale(pixels, w, h)
      fun bandDarkFrac(x0: Int, y0: Int, x1: Int, y1: Int): Double {
        val cx0 = x0.coerceIn(0, w)
        val cx1 = x1.coerceIn(0, w)
        val cy0 = y0.coerceIn(0, h)
        val cy1 = y1.coerceIn(0, h)
        if (cx1 <= cx0 || cy1 <= cy0) return 0.0
        var dark = 0L
        var n = 0L
        var y = cy0
        while (y < cy1) {
          var x = cx0
          while (x < cx1) {
            if (gray[y * w + x] <= TRIM_DARK_LUMA) dark++
            n++
            x += 2
          }
          y += 2
        }
        if (n == 0L) return 0.0
        return dark.toDouble() / n
      }
      fun hasText(frac: Double): Boolean = frac >= TRIM_TEXT_MIN_DARK && frac <= TRIM_TEXT_MAX_DARK
      var left = trim.left
      var top = trim.top
      var right = trim.right
      var bottom = trim.bottom
      if (left > 0.0 && hasText(bandDarkFrac(0, 0, (left * w).roundToInt(), h))) left = 0.0
      if (right > 0.0 && hasText(bandDarkFrac(w - (right * w).roundToInt(), 0, w, h))) right = 0.0
      if (top > 0.0 && hasText(bandDarkFrac(0, 0, w, (top * h).roundToInt()))) top = 0.0
      if (bottom > 0.0 && hasText(bandDarkFrac(0, h - (bottom * h).roundToInt(), w, h))) bottom = 0.0
      return CropFractions(left, top, right, bottom)
    } catch (_: Exception) {
      return trim
    }
  }

  /**
   * Perspective warp of `quad` into an upright image (nearest neighbor,
   * long edge capped at [MEASURE_LONG_EDGE]). Null when the quad is
   * degenerate. Corner-exact: output corners sample the quad corners.
   */
  fun warpQuad(
    pixels: IntArray,
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>
  ): Warped? {
    try {
      if (quad.size != 4 || w <= 0 || h <= 0 || pixels.size < w * h) return null
      if (!EditMath.isValidQuad(quad)) return null
      val (tw0, th0) = EditMath.quadTargetSize(quad, w, h)
      if (tw0 <= 0 || th0 <= 0) return null
      val longest = maxOf(tw0, th0)
      val scale = if (longest > MEASURE_LONG_EDGE) MEASURE_LONG_EDGE.toDouble() / longest else 1.0
      val tw = maxOf(1, (tw0 * scale).roundToInt())
      val th = maxOf(1, (th0 * scale).roundToInt())
      if (tw.toLong() * th > 4_000_000L) return null
      // A 1 px side cannot carry a projection profile; degenerate.
      if (tw < 2 || th < 2) return null
      val srcPx = DoubleArray(8)
      for (idx in 0 until 4) {
        srcPx[idx * 2] = quad[idx].x * (w - 1)
        srcPx[idx * 2 + 1] = quad[idx].y * (h - 1)
      }
      val mat = solveHomography(tw.toDouble(), th.toDouble(), srcPx) ?: return null
      val out = IntArray(tw * th)
      for (y in 0 until th) {
        if (y % 64 == 0 && interrupted()) return null
        for (x in 0 until tw) {
          val denom = mat[6] * x + mat[7] * y + 1.0
          if (!denom.isFinite() || abs(denom) < 1e-9) continue
          val sx = ((mat[0] * x + mat[1] * y + mat[2]) / denom).roundToInt().coerceIn(0, w - 1)
          val sy = ((mat[3] * x + mat[4] * y + mat[5]) / denom).roundToInt().coerceIn(0, h - 1)
          out[y * tw + x] = pixels[sy * w + sx]
        }
      }
      return Warped(out, tw, th)
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * Direct homography output (X, Y) -> source: 4 output corners
   * (0,0)-(W,0)-(W,H)-(0,H) onto the quad pixels, with W = outW - 1
   * and H = outH - 1 so output corners sample the quad corners
   * exactly. 8x8 partial-pivot Gaussian elimination, h33 = 1.
   */
  internal fun solveHomography(
    outW: Double,
    outH: Double,
    srcPx: DoubleArray
  ): DoubleArray? {
    if (srcPx.size != 8) return null
    if (!(outW > 1.0) || !(outH > 1.0)) return null
    val dstX = doubleArrayOf(0.0, outW - 1.0, outW - 1.0, 0.0)
    val dstY = doubleArrayOf(0.0, 0.0, outH - 1.0, outH - 1.0)
    // Augmented 8x9: unknowns h11,h12,h13,h21,h22,h23,h31,h32.
    val a = Array(8) { DoubleArray(9) }
    for (p in 0 until 4) {
      val x = dstX[p]
      val y = dstY[p]
      val xp = srcPx[p * 2]
      val yp = srcPx[p * 2 + 1]
      if (!x.isFinite() || !y.isFinite() || !xp.isFinite() || !yp.isFinite()) return null
      val r0 = a[p * 2]
      r0[0] = -x; r0[1] = -y; r0[2] = -1.0
      r0[6] = xp * x; r0[7] = xp * y; r0[8] = -xp
      val r1 = a[p * 2 + 1]
      r1[3] = -x; r1[4] = -y; r1[5] = -1.0
      r1[6] = yp * x; r1[7] = yp * y; r1[8] = -yp
    }
    for (col in 0 until 8) {
      var pivot = col
      for (row in col + 1 until 8) {
        if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
      }
      if (abs(a[pivot][col]) < 1e-12) return null
      if (pivot != col) {
        val tmp = a[pivot]
        a[pivot] = a[col]
        a[col] = tmp
      }
      for (row in col + 1 until 8) {
        val factor = a[row][col] / a[col][col]
        if (factor == 0.0) continue
        for (k in col until 9) a[row][k] -= factor * a[col][k]
      }
    }
    val h = DoubleArray(9)
    for (row in 7 downTo 0) {
      var sum = a[row][8]
      for (k in row + 1 until 8) sum -= a[row][k] * h[k]
      if (abs(a[row][row]) < 1e-12) return null
      h[row] = sum / a[row][row]
      if (!h[row].isFinite()) return null
    }
    h[8] = 1.0
    return h
  }

  /** Otsu threshold of a grayscale image (0-255). */
  internal fun otsuThreshold(gray: IntArray): Double {
    val hist = IntArray(256)
    for (v in gray) hist[v.coerceIn(0, 255)]++
    val total = gray.size.toDouble()
    if (total <= 0.0) return 128.0
    var sumAll = 0.0
    for (b in 0 until 256) sumAll += b * hist[b]
    var sumB = 0.0
    var wB = 0.0
    var bestVar = -1.0
    var thresh = 128
    for (b in 0 until 256) {
      wB += hist[b]
      if (wB == 0.0) continue
      val wF = total - wB
      if (wF == 0.0) break
      sumB += b * hist[b]
      val mB = sumB / wB
      val mF = (sumAll - sumB) / wF
      val between = wB * wF * (mB - mF) * (mB - mF)
      if (between > bestVar) {
        bestVar = between
        thresh = b
      }
    }
    return thresh.toDouble()
  }

  private fun variance(hist: IntArray): Double {
    if (hist.isEmpty()) return 0.0
    var sum = 0.0
    for (v in hist) sum += v
    val mean = sum / hist.size
    var acc = 0.0
    for (v in hist) {
      val d = v - mean
      acc += d * d
    }
    return acc / hist.size
  }

  private fun interrupted(): Boolean = Thread.currentThread().isInterrupted

  private data class Quadruple(val first: Int, val second: Int, val third: Int, val fourth: Int)
}
