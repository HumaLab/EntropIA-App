package app.tauri.capture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Page orientation (R9d S9a/S9e): which quarter-turn correction makes the
 * warped page upright, as the existing `rotationDegrees` edit param (so
 * the editor shows it and Restablecer undoes it).
 *
 * Two stages on the warped page (downscaled to ~1000 px long edge):
 *
 * 1. Line direction: Sauvola-binarize, compare horizontal vs vertical
 *    projection-profile variance over the central 70 % (borders excluded
 *    so thumbs and desk slivers do not vote). The family with the larger
 *    variance wins only when the ratio is clear ([FAMILY_MIN_RATIO]).
 *    Horizontal text: rows vary (lines vs gaps), columns stay flat;
 *    vertical (sideways) text: the opposite.
 * 2. Up/down within the family: segment text lines from the profile,
 *    estimate per line the x-height core (rows/cols with >= 50 % of the
 *    line peak ink), count ink above vs below the core (horizontal) or
 *    right vs left of the core (vertical). Latin/Spanish printed text
 *    has clearly more ascender ink than descender ink, so the ascender
 *    side is up. Applied only when |score| clears [ASCENDER_MIN_ABS].
 *
 * Otherwise no rotation (0) with the reason logged (`low-ink`,
 * `low-family-ratio=…`, `few-lines`, `low-ascender=…`). Blank, noise and
 * photo-like images have no line structure and return none.
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major), no new dependencies.
 */
object PageOrientation {
  /** Working size: long edge after downscaling (px). */
  const val ORIENTATION_LONG_EDGE = 1000

  /** Family gate: max(varH,varV)/min(...) must reach this to decide. */
  const val FAMILY_MIN_RATIO = 1.20

  /** Up/down gate: |ascender score| must reach this. */
  const val ASCENDER_MIN_ABS = 0.25

  /** Central measurement window: 15 % borders excluded each side. */
  const val BORDER_EXCLUDE_FRACTION = 0.15

  /**
   * Text-line peak floor: rows/cols above 20 % of max are lines.
   * R9d calibration: 10 % merges neighbouring text lines on real
   * 800 px warps (gap ink from bleed/highlights), 25 % shaves the
   * sparse ascender rows off synthetic pages. 20 % separates gaps
   * from ascenders on both.
   */
  const val LINE_PEAK_FRACTION = 0.20

  /** X-height core: rows/cols with >= 50 % of the line peak. */
  const val CORE_PEAK_FRACTION = 0.5

  /** Minimum text lines to trust the ascender vote. */
  const val MIN_LINES = 3

  /** Ink gates for the central window (blank vs solid). */
  const val MIN_DARK_FRACTION = 0.005
  const val MAX_DARK_FRACTION = 0.6

  /** Sauvola window radius and constants (text vs shading). */
  const val SAUVOLA_RADIUS = 15
  const val SAUVOLA_K = 0.34
  const val SAUVOLA_R = 128.0

  data class Result(
    val rotationDegrees: Int = 0,
    val confidence: Double = 0.0,
    val reason: String = "none",
    val familyRatio: Double = 1.0,
    val ascenderScore: Double = 0.0
  )

  fun estimate(pixels: IntArray, w: Int, h: Int): Result {
    if (w < 40 || h < 40 || pixels.size < w * h) return Result(0, 0.0, "tiny", 1.0, 0.0)
    try {
      // Working decode at ~1000 px long edge (the warped page is
      // already <= 800 px, so this is usually a no-op).
      val longEdge = max(w, h)
      val scale = if (longEdge > ORIENTATION_LONG_EDGE) ORIENTATION_LONG_EDGE.toDouble() / longEdge else 1.0
      val dw = max(1, (w * scale).roundToInt())
      val dh = max(1, (h * scale).roundToInt())
      if (dw < 40 || dh < 40) return Result(0, 0.0, "tiny", 1.0, 0.0)
      val work = if (scale == 1.0) pixels.copyOf(dw * dh) else downscaleBox(pixels, w, h, dw, dh)
      if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
      val luma = IntArray(dw * dh)
      for (i in 0 until dw * dh) {
        val c = work[i]
        luma[i] = (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
      }
      val dark = sauvola(luma, dw, dh)
      if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
      // Central window: borders (thumbs, desk slivers) do not vote.
      val bx = (dw * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, dw / 2)
      val by = (dh * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, dh / 2)
      val cw = dw - 2 * bx
      val ch = dh - 2 * by
      if (cw < 20 || ch < 20) return Result(0, 0.0, "tiny-central", 1.0, 0.0)
      var darkN = 0L
      val row = DoubleArray(ch)
      val col = DoubleArray(cw)
      for (y in 0 until ch) {
        var rs = 0.0
        for (x in 0 until cw) {
          if (dark[(y + by) * dw + (x + bx)]) {
            darkN++
            rs++
            col[x]++
          }
        }
        row[y] = rs
      }
      val total = cw.toLong() * ch
      val darkFrac = darkN.toDouble() / total
      if (!(darkFrac.isFinite()) || darkFrac < MIN_DARK_FRACTION || darkFrac > MAX_DARK_FRACTION) {
        return Result(0, 0.0, "low-ink=$darkFrac", 1.0, 0.0)
      }
      val varR = variance(row)
      val varC = variance(col)
      if (!varR.isFinite() || !varC.isFinite()) return Result(0, 0.0, "low-ink=$darkFrac", 1.0, 0.0)
      val lo = min(varR, varC)
      val hi = max(varR, varC)
      val ratio = if (lo < 1e-9) {
        if (hi < 1e-9) 1.0 else Double.POSITIVE_INFINITY
      } else hi / lo
      if (!ratio.isFinite() && ratio != Double.POSITIVE_INFINITY) {
        return Result(0, 0.0, "low-family-ratio=$ratio", ratio, 0.0)
      }
      if (ratio < FAMILY_MIN_RATIO) {
        return Result(0, 0.0, "low-family-ratio=$ratio", ratio, 0.0)
      }
      val horizontal = varR > varC
      if (interrupted()) return Result(0, 0.0, "cancelled", ratio, 0.0)
      if (horizontal) {
        val (score, lines) = ascenderHorizontal(row)
        if (lines < MIN_LINES) return Result(0, 0.0, "few-lines=$lines", ratio, score)
        if (abs(score) < ASCENDER_MIN_ABS) return Result(0, 0.0, "low-ascender=$score", ratio, score)
        val rot = if (score > 0) 0 else 180
        return Result(rot, abs(score), if (rot == 0) "upright" else "upside-down", ratio, score)
      } else {
        val (score, lines) = ascenderVertical(col)
        if (lines < MIN_LINES) return Result(0, 0.0, "few-lines=$lines", ratio, score)
        if (abs(score) < ASCENDER_MIN_ABS) return Result(0, 0.0, "low-ascender=$score", ratio, score)
        // Up is right (score > 0): right becomes top with a CCW turn,
        // which is 270 clockwise in the edit-param convention.
        val rot = if (score > 0) 270 else 90
        return Result(rot, abs(score), if (rot == 270) "sideways-ccw" else "sideways-cw", ratio, score)
      }
    } catch (_: Exception) {
      return Result(0, 0.0, "failed", 1.0, 0.0)
    }
  }

  /**
   * Horizontal family: rows are lines. Core = rows with >= 50 % of the
   * line peak (x-height band); above/below counts are ascenders vs
   * descenders. Returns (score, lines) with score =
   * (above-below)/(above+below).
   */
  internal fun ascenderHorizontal(row: DoubleArray): Pair<Double, Int> {
    if (row.isEmpty()) return Pair(0.0, 0)
    var peak = 0.0
    for (v in row) if (v > peak) peak = v
    if (!(peak > 0.0)) return Pair(0.0, 0)
    val thr = peak * LINE_PEAK_FRACTION
    var above = 0.0
    var below = 0.0
    var lines = 0
    var y = 0
    while (y < row.size) {
      if (interrupted()) break
      if (row[y] <= thr) {
        y++
        continue
      }
      val y0 = y
      while (y < row.size && row[y] > thr) y++
      val y1 = y
      val h = y1 - y0
      if (h < 4) continue
      var linePeak = 0.0
      for (k in y0 until y1) if (row[k] > linePeak) linePeak = row[k]
      if (!(linePeak > 0.0)) continue
      val coreFloor = linePeak * CORE_PEAK_FRACTION
      var c0 = y0
      while (c0 < y1 && row[c0] < coreFloor) c0++
      var c1 = y1 - 1
      while (c1 >= y0 && row[c1] < coreFloor) c1--
      if (c1 < c0) continue
      var a = 0.0
      for (k in y0 until c0) a += row[k]
      var b = 0.0
      for (k in (c1 + 1) until y1) b += row[k]
      above += a
      below += b
      lines++
    }
    val tot = above + below
    if (!(tot > 0.0)) return Pair(0.0, lines)
    return Pair((above - below) / tot, lines)
  }

  /**
   * Vertical family: columns are lines (sideways text). Core = cols
   * with >= 50 % of the line peak; right/left counts are ascenders vs
   * descenders when up is right. Returns (score, lines) with score =
   * (right-left)/(right+left).
   */
  internal fun ascenderVertical(col: DoubleArray): Pair<Double, Int> {
    if (col.isEmpty()) return Pair(0.0, 0)
    var peak = 0.0
    for (v in col) if (v > peak) peak = v
    if (!(peak > 0.0)) return Pair(0.0, 0)
    val thr = peak * LINE_PEAK_FRACTION
    var right = 0.0
    var left = 0.0
    var lines = 0
    var x = 0
    while (x < col.size) {
      if (interrupted()) break
      if (col[x] <= thr) {
        x++
        continue
      }
      val x0 = x
      while (x < col.size && col[x] > thr) x++
      val x1 = x
      val w = x1 - x0
      if (w < 4) continue
      var linePeak = 0.0
      for (k in x0 until x1) if (col[k] > linePeak) linePeak = col[k]
      if (!(linePeak > 0.0)) continue
      val coreFloor = linePeak * CORE_PEAK_FRACTION
      var c0 = x0
      while (c0 < x1 && col[c0] < coreFloor) c0++
      var c1 = x1 - 1
      while (c1 >= x0 && col[c1] < coreFloor) c1--
      if (c1 < c0) continue
      var l = 0.0
      for (k in x0 until c0) l += col[k]
      var r = 0.0
      for (k in (c1 + 1) until x1) r += col[k]
      left += l
      right += r
      lines++
    }
    val tot = left + right
    if (!(tot > 0.0)) return Pair(0.0, lines)
    return Pair((right - left) / tot, lines)
  }

  /** Sauvola binarization (dark = ink) with integral images. */
  internal fun sauvola(luma: IntArray, w: Int, h: Int): BooleanArray {
    val out = BooleanArray(w * h)
    try {
      val intSum = LongArray((w + 1) * (h + 1))
      val intSq = LongArray((w + 1) * (h + 1))
      for (y in 0 until h) {
        var rowSum = 0L
        var rowSq = 0L
        for (x in 0 until w) {
          val v = luma[y * w + x].toLong().coerceIn(0, 255)
          rowSum += v
          rowSq += v * v
          val idx = (y + 1) * (w + 1) + (x + 1)
          intSum[idx] = intSum[y * (w + 1) + (x + 1)] + rowSum
          intSq[idx] = intSq[y * (w + 1) + (x + 1)] + rowSq
        }
      }
      fun rectSum(int: LongArray, x0: Int, y0: Int, x1: Int, y1: Int): Long {
        // [x0,x1) x [y0,y1), clamped.
        val a = int[y1 * (w + 1) + x1]
        val b = int[y0 * (w + 1) + x1]
        val c = int[y1 * (w + 1) + x0]
        val d = int[y0 * (w + 1) + x0]
        return a - b - c + d
      }
      val r = SAUVOLA_RADIUS
      for (y in 0 until h) {
        if (y % 128 == 0 && interrupted()) return out
        val y0 = max(0, y - r)
        val y1 = min(h, y + r + 1)
        for (x in 0 until w) {
          val x0 = max(0, x - r)
          val x1 = min(w, x + r + 1)
          val area = (x1 - x0) * (y1 - y0)
          if (area <= 0) continue
          val s = rectSum(intSum, x0, y0, x1, y1).toDouble()
          val sq = rectSum(intSq, x0, y0, x1, y1).toDouble()
          val mean = s / area
          val variance = max(0.0, sq / area - mean * mean)
          val std = sqrt(variance)
          val thresh = mean * (1.0 + SAUVOLA_K * (std / SAUVOLA_R - 1.0))
          out[y * w + x] = luma[y * w + x] < thresh
        }
      }
    } catch (_: Exception) {
    }
    return out
  }

  internal fun downscaleBox(pixels: IntArray, w: Int, h: Int, dw: Int, dh: Int): IntArray {
    val out = IntArray(dw * dh)
    for (y in 0 until dh) {
      val y0 = (y * h / dh).coerceIn(0, h - 1)
      val y1 = ((y + 1) * h / dh).coerceIn(y0 + 1, h)
      for (x in 0 until dw) {
        val x0 = (x * w / dw).coerceIn(0, w - 1)
        val x1 = ((x + 1) * w / dw).coerceIn(x0 + 1, w)
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0L
        for (yy in y0 until y1) {
          for (xx in x0 until x1) {
            val c = pixels[yy * w + xx]
            r += (c shr 16) and 0xFF
            g += (c shr 8) and 0xFF
            b += c and 0xFF
            n++
          }
        }
        if (n == 0L) n = 1
        out[y * dw + x] = (0xFF shl 24) or
          ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
      }
    }
    return out
  }

  private fun variance(v: DoubleArray): Double {
    if (v.isEmpty()) return 0.0
    var sum = 0.0
    for (x in v) sum += x
    val mean = sum / v.size
    var acc = 0.0
    for (x in v) {
      val d = x - mean
      acc += d * d
    }
    return acc / v.size
  }

  private fun interrupted(): Boolean = Thread.currentThread().isInterrupted
}
