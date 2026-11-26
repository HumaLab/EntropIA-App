package app.tauri.capture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Page orientation (R9 S9a/S9e): which quarter-turn correction makes the
 * warped page upright, as the existing `rotationDegrees` edit param (so
 * the editor shows it and Restablecer undoes it).
 *
 * R9e rewrite. The R9d projection-profile variance gate (1.20) collapsed
 * on real pages (field ratios 1.09-1.16 on ~800 px warps of small text):
 * at that scale the strips are fragmented by bleed/blur/JPEG and the
 * gutters are filled with show-through, so raw row and column profiles
 * look equally flat — and a few degrees of residual keystone (which the
 * deskew stage cannot read on the same mushy profiles) smear the strips
 * across neighbouring columns entirely. Resolution alone does not fix
 * it: the information is recovered morphologically instead.
 *
 * Two stages on the warped page (downscaled to [ORIENTATION_LONG_EDGE]
 * at most; the full `correct` pipeline feeds a ~1600 px warp with real
 * detail for the ascender vote):
 *
 * 1. Line direction: Sauvola-binarize, then heal the fragmentation with
 *    a small symmetric closing (run-length fill of gaps <= N in rows
 *    then columns) at three scale-relative gaps. Connected ink bars
 *    (8-connectivity) vote by mass: elongated horizontal bars vote H,
 *    elongated vertical bars vote V. The family wins only with a clear
 *    mass majority ([FAMILY_MAJORITY]) over a minimum ink share
 *    ([MIN_VOTE_FRACTION]) and count ([MIN_LINES]). Fragmented small
 *    text still forms tall bars after a 1-2 px heal (field pages vote
 *    100 % V); blurred gutters never bridge the inter-line spacing at
 *    these small gaps, so noise, blank and photo-like images cast
 *    (almost) no elongated votes and yield none.
 * 2. Up/down within the family: per voting bar, the x-height core is the
 *    profile band with >= 50 % of the bar peak (on the raw ink inside
 *    the bar bbox); ink on the ascender side vs the descender side is
 *    counted and each bar casts one equal vote. Latin/Spanish printed
 *    text has clearly more ascender ink than descender ink, so the
 *    ascender side is up. Applied only when |mean bar score| clears
 *    [ASCENDER_MIN_ABS] with at least [MIN_LINES] scored bars.
 *
 * Otherwise no rotation (0) with the reason logged (`low-ink`,
 * `low-vote=…`, `few-bars=…`, `low-majority=…`, `low-ascender=…`).
 * Blank, noise and photo-like images have no elongated bars and return
 * none.
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major), no new dependencies.
 */
object PageOrientation {
  /** Working size: long edge downscaled to at most this (px). */
  const val ORIENTATION_LONG_EDGE = 1600

  /**
   * Family gate: the winning direction must hold this share of the
   * voting bar mass. Field pages vote 1.00, synthetics >= 0.97, so 0.70
   * passes both with margin while mixed content abstains.
   */
  const val FAMILY_MAJORITY = 0.70

  /**
   * Family gate: voting bars must cover this share of the central
   * window. Real pages vote 0.12-0.40, synthetics >= 0.10; blank, noise
   * and photo-like images vote ~0 and yield none.
   */
  const val MIN_VOTE_FRACTION = 0.02

  /** Up/down gate: |mean per-bar ascender score| must reach this. */
  const val ASCENDER_MIN_ABS = 0.10

  /** Central measurement window: 15 % borders excluded each side. */
  const val BORDER_EXCLUDE_FRACTION = 0.15

  /** X-height core: profile rows/cols with >= 50 % of the bar peak. */
  const val CORE_PEAK_FRACTION = 0.5

  /**
   * Minimum voting bars to trust either vote (also the ascender bar
   * quorum). Field pages yield hundreds, synthetics >= 9.
   */
  const val MIN_LINES = 3

  /** A bar votes only when its long side is this multiple of the short. */
  const val ELONG_MIN = 3.0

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
    /** Majority mass share of the winning direction (1.0 = unanimous). */
    val familyRatio: Double = 1.0,
    val ascenderScore: Double = 0.0
  )

  fun estimate(pixels: IntArray, w: Int, h: Int): Result {
    if (w < 40 || h < 40 || pixels.size < w * h) return Result(0, 0.0, "tiny", 1.0, 0.0)
    try {
      // Working decode at ~1600 px long edge at most.
      val longEdge = max(w, h)
      val scale = if (longEdge > ORIENTATION_LONG_EDGE) ORIENTATION_LONG_EDGE.toDouble() / longEdge else 1.0
      val dw = max(1, (w * scale).roundToInt())
      val dh = max(1, (h * scale).roundToInt())
      if (dw < 40 || dh < 40) return Result(0, 0.0, "tiny", 1.0, 0.0)
      // At full scale the warp pixels are read-only below: use them in
      // place instead of copying ~2M ints (identical values, no copy).
      val work = if (scale == 1.0) pixels else downscaleBox(pixels, w, h, dw, dh)
      if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
      val luma = IntArray(dw * dh)
      for (i in 0 until dw * dh) {
        val c = work[i]
        luma[i] = (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
      }
      // Central window: borders (thumbs, desk slivers) do not vote.
      val bx = (dw * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, dw / 2)
      val by = (dh * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, dh / 2)
      val cw = dw - 2 * bx
      val ch = dh - 2 * by
      if (cw < 20 || ch < 20) return Result(0, 0.0, "tiny-central", 1.0, 0.0)
      // Only the central window votes, so Sauvola binarizes the
      // halo-extended crop when the excluded borders leave room: every
      // central window then lies fully inside the crop, reading the
      // same luma pixels through the same sums -- identical ink, about
      // half the integral work on production sizes. Small warps keep
      // the full-frame path.
      val halo = SAUVOLA_RADIUS + 1
      val ink = BooleanArray(cw * ch)
      if (bx > halo && by > halo) {
        if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
        val hx0 = bx - halo
        val hy0 = by - halo
        val hx1 = dw - bx + halo
        val hy1 = dh - by + halo
        val hcw = hx1 - hx0
        val hch = hy1 - hy0
        val crop = IntArray(hcw * hch)
        for (y in hy0 until hy1) {
          System.arraycopy(luma, y * dw + hx0, crop, (y - hy0) * hcw, hcw)
        }
        if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
        val darkCrop = sauvola(crop, hcw, hch)
        for (y in 0 until ch) {
          val src = (y + halo) * hcw + halo
          System.arraycopy(darkCrop, src, ink, y * cw, cw)
        }
      } else {
        val dark = sauvola(luma, dw, dh)
        if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
        for (y in 0 until ch) {
          for (x in 0 until cw) {
            ink[y * cw + x] = dark[(y + by) * dw + (x + bx)]
          }
        }
      }
      if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
      var darkN = 0L
      for (d in ink) if (d) darkN++
      val total = cw.toLong() * ch
      val darkFrac = darkN.toDouble() / total
      if (!(darkFrac.isFinite()) || darkFrac < MIN_DARK_FRACTION || darkFrac > MAX_DARK_FRACTION) {
        return Result(0, 0.0, "low-ink=$darkFrac", 1.0, 0.0)
      }
      if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
      // Family: heal fragmentation with a small symmetric closing at
      // three scale-relative gaps, then let elongated bars vote.
      val longSide = max(cw, ch)
      val gaps = intArrayOf(
        max(1, (longSide / 280.0).roundToInt()),
        max(1, (longSide / 93.0).roundToInt()),
        max(1, (longSide / 47.0).roundToInt())
      )
      var hMass = 0L
      var vMass = 0L
      var hBars = 0
      var vBars = 0
      val hScores = mutableListOf<Double>()
      val vScores = mutableListOf<Double>()
      for (gap in gaps) {
        if (interrupted()) return Result(0, 0.0, "cancelled", 1.0, 0.0)
        val closed = closeBoth(ink, cw, ch, gap)
        val bars = collectBars(closed, cw, ch)
        for (bar in bars) {
          if (bar.pixels < minBarArea(cw, ch)) continue
          val bw = bar.x1 - bar.x0 + 1
          val bh = bar.y1 - bar.y0 + 1
          val elong = max(bw, bh).toDouble() / max(min(bw, bh), 1)
          if (!(elong >= ELONG_MIN)) continue
          val score = barAscender(ink, cw, ch, bar, bw > bh) ?: continue
          if (bw > bh) {
            hMass += bar.pixels
            hBars++
            hScores.add(score)
          } else {
            vMass += bar.pixels
            vBars++
            vScores.add(score)
          }
        }
      }
      val voting = hMass + vMass
      if (voting <= 0L) return Result(0, 0.0, "low-vote=0", 1.0, 0.0)
      val voteFrac = voting.toDouble() / total
      if (!(voteFrac >= MIN_VOTE_FRACTION)) {
        return Result(0, 0.0, "low-vote=$voteFrac", 1.0, 0.0)
      }
      val horizontal = hMass >= vMass
      val majority = (max(hMass, vMass)).toDouble() / voting
      if (!(majority >= FAMILY_MAJORITY)) {
        return Result(0, 0.0, "low-majority=$majority", majority, 0.0)
      }
      if (horizontal) {
        if (hBars < MIN_LINES) {
          return Result(0, 0.0, "few-bars=$hBars", majority, 0.0)
        }
        val score = if (hScores.isEmpty()) 0.0 else hScores.average()
        if (!(abs(score) >= ASCENDER_MIN_ABS)) {
          return Result(0, 0.0, "low-ascender=$score", majority, score)
        }
        val rot = if (score > 0) 0 else 180
        return Result(rot, abs(score), if (rot == 0) "upright" else "upside-down", majority, score)
      } else {
        if (vBars < MIN_LINES) {
          return Result(0, 0.0, "few-bars=$vBars", majority, 0.0)
        }
        val score = if (vScores.isEmpty()) 0.0 else vScores.average()
        if (!(abs(score) >= ASCENDER_MIN_ABS)) {
          return Result(0, 0.0, "low-ascender=$score", majority, score)
        }
        // Up is right (score > 0): right becomes top with a CCW turn,
        // which is 270 clockwise in the edit-param convention.
        val rot = if (score > 0) 270 else 90
        return Result(rot, abs(score), if (rot == 270) "sideways-ccw" else "sideways-cw", majority, score)
      }
    } catch (_: Exception) {
      return Result(0, 0.0, "failed", 1.0, 0.0)
    }
  }

  internal data class Bar(
    val pixels: Int,
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int
  )

  private fun minBarArea(cw: Int, ch: Int): Int =
    max(12, (cw.toLong() * ch / 10000).toInt())

  /**
   * Symmetric small closing: fill white runs of at most [gap] flanked
   * by ink along rows, then along columns. Heals the glyph
   * fragmentation (bleed/blur/JPEG at warp scale) without bridging the
   * much wider inter-line gutters.
   */
  internal fun closeBoth(ink: BooleanArray, cw: Int, ch: Int, gap: Int): BooleanArray {
    if (gap <= 0) return ink.copyOf()
    val rows = BooleanArray(cw * ch)
    for (y in 0 until ch) {
      val base = y * cw
      var x = 0
      // Copy first: runs are filled between flanking ink.
      for (xx in 0 until cw) rows[base + xx] = ink[base + xx]
      var prev = -1
      while (x < cw) {
        if (ink[base + x]) {
          if (prev >= 0 && x - prev - 1 in 1..gap) {
            for (f in (prev + 1) until x) rows[base + f] = true
          }
          prev = x
        }
        x++
      }
    }
    val out = BooleanArray(cw * ch)
    for (x in 0 until cw) {
      var prev = -1
      for (y in 0 until ch) {
        out[y * cw + x] = rows[y * cw + x]
        if (rows[y * cw + x]) {
          if (prev >= 0 && y - prev - 1 in 1..gap) {
            for (f in (prev + 1) until y) out[f * cw + x] = true
          }
          prev = y
        }
      }
    }
    return out
  }

  /**
   * Connected ink bars (8-connectivity) of the closed image, as bbox +
   * pixel count. Iterative flood fill; visits each pixel once.
   */
  internal fun collectBars(closed: BooleanArray, cw: Int, ch: Int): List<Bar> {
    val seen = BooleanArray(cw * ch)
    val bars = mutableListOf<Bar>()
    val stack = ArrayDeque<Int>()
    for (i in closed.indices) {
      if (!closed[i] || seen[i]) continue
      stack.clear()
      stack.add(i)
      seen[i] = true
      var n = 0
      var x0 = cw
      var y0 = ch
      var x1 = -1
      var y1 = -1
      while (stack.isNotEmpty()) {
        if (stack.size and 1023 == 0 && interrupted()) return bars
        val cur = stack.removeLast()
        val cx = cur % cw
        val cy = cur / cw
        n++
        if (cx < x0) x0 = cx
        if (cx > x1) x1 = cx
        if (cy < y0) y0 = cy
        if (cy > y1) y1 = cy
        for (dy in -1..1) {
          val ny = cy + dy
          if (ny < 0 || ny >= ch) continue
          for (dx in -1..1) {
            if (dx == 0 && dy == 0) continue
            val nx = cx + dx
            if (nx < 0 || nx >= cw) continue
            val ni = ny * cw + nx
            if (closed[ni] && !seen[ni]) {
              seen[ni] = true
              stack.add(ni)
            }
          }
        }
      }
      if (x1 >= x0 && y1 >= y0) bars.add(Bar(n, x0, y0, x1, y1))
    }
    return bars
  }

  /**
   * One bar's ascender vote from the RAW ink inside its bbox (padded by
   * 1 px): the x-height core is the profile band with >= 50 % of the
   * bar peak; ink on the ascender side vs the descender side gives
   * (asc-desc)/(asc+desc), or null when the bar carries no flanking ink.
   * For a horizontal bar the ascender side is above (score > 0 means up
   * is up); for a vertical bar it is right (score > 0 means up is right).
   */
  internal fun barAscender(
    ink: BooleanArray,
    cw: Int,
    ch: Int,
    bar: Bar,
    horizontal: Boolean
  ): Double? {
    val xa = max(0, bar.x0 - 1)
    val xb = min(cw - 1, bar.x1 + 1)
    val ya = max(0, bar.y0 - 1)
    val yb = min(ch - 1, bar.y1 + 1)
    val w = xb - xa + 1
    val h = yb - ya + 1
    if (w <= 0 || h <= 0) return null
    if (horizontal) {
      var peak = 0.0
      val prof = DoubleArray(h)
      for (y in 0 until h) {
        var s = 0.0
        val base = (ya + y) * cw + xa
        for (x in 0 until w) if (ink[base + x]) s++
        prof[y] = s
        if (s > peak) peak = s
      }
      if (!(peak > 0.0)) return null
      val floor = peak * CORE_PEAK_FRACTION
      var c0 = 0
      while (c0 < h && prof[c0] < floor) c0++
      var c1 = h - 1
      while (c1 >= 0 && prof[c1] < floor) c1--
      if (c1 <= c0) return null
      var above = 0.0
      for (y in 0 until c0) above += prof[y]
      var below = 0.0
      for (y in (c1 + 1) until h) below += prof[y]
      val tot = above + below
      if (!(tot > 0.0)) return null
      return (above - below) / tot
    } else {
      var peak = 0.0
      val prof = DoubleArray(w)
      for (x in 0 until w) {
        var s = 0.0
        for (y in 0 until h) if (ink[(ya + y) * cw + xa + x]) s++
        prof[x] = s
        if (s > peak) peak = s
      }
      if (!(peak > 0.0)) return null
      val floor = peak * CORE_PEAK_FRACTION
      var c0 = 0
      while (c0 < w && prof[c0] < floor) c0++
      var c1 = w - 1
      while (c1 >= 0 && prof[c1] < floor) c1--
      if (c1 <= c0) return null
      var left = 0.0
      for (x in 0 until c0) left += prof[x]
      var right = 0.0
      for (x in (c1 + 1) until w) right += prof[x]
      val tot = left + right
      if (!(tot > 0.0)) return null
      return (right - left) / tot
    }
  }

  /**
   * Sauvola binarization (dark = ink) with integral images.
   *
   * The sum integral is 32-bit: the capped work image holds at most
   * 1600x1600 px, so the largest window sum is 255 x 2.56M = 653M <
   * 2^31 -- exact, halving the integral memory (the squares still need
   * 64-bit). The window reads are inlined locals; same formula.
   */
  internal fun sauvola(luma: IntArray, w: Int, h: Int): BooleanArray {
    val out = BooleanArray(w * h)
    try {
      val stride = w + 1
      val intSum = IntArray(stride * (h + 1))
      val intSq = LongArray(stride * (h + 1))
      for (y in 0 until h) {
        var rowSum = 0
        var rowSq = 0L
        val prev = y * stride
        val cur = (y + 1) * stride
        val lrow = y * w
        for (x in 0 until w) {
          var v = luma[lrow + x]
          if (v < 0) v = 0 else if (v > 255) v = 255
          rowSum += v
          rowSq += v.toLong() * v
          intSum[cur + x + 1] = intSum[prev + x + 1] + rowSum
          intSq[cur + x + 1] = intSq[prev + x + 1] + rowSq
        }
      }
      val r = SAUVOLA_RADIUS
      for (y in 0 until h) {
        if (y % 128 == 0 && interrupted()) return out
        val y0 = max(0, y - r)
        val y1 = min(h, y + r + 1)
        val r0 = y0 * stride
        val r1 = y1 * stride
        val lrow = y * w
        for (x in 0 until w) {
          val x0 = max(0, x - r)
          val x1 = min(w, x + r + 1)
          val area = (x1 - x0) * (y1 - y0)
          if (area <= 0) continue
          val s = (intSum[r1 + x1] - intSum[r0 + x1] - intSum[r1 + x0] + intSum[r0 + x0]).toDouble()
          val sq = (intSq[r1 + x1] - intSq[r0 + x1] - intSq[r1 + x0] + intSq[r0 + x0]).toDouble()
          val mean = s / area
          val variance = max(0.0, sq / area - mean * mean)
          val std = sqrt(variance)
          val thresh = mean * (1.0 + SAUVOLA_K * (std / SAUVOLA_R - 1.0))
          out[lrow + x] = luma[lrow + x] < thresh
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

  private fun interrupted(): Boolean = Thread.currentThread().isInterrupted
}
