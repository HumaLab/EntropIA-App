package app.tauri.capture

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Automatic corner suggestion (T10 S6c, decision L10): pure Kotlin, no
 * OpenCV/ONNX/new dependencies.
 *
 * Pipeline (own implementation, documented):
 * 1. Grayscale (luma) from the ARGB `IntArray`.
 * 2. Gaussian blur 5x5 (sigma ~1.0) to suppress noise.
 * 3. Sobel gradient magnitude; early `null` when the strongest edge is
 *    below [MIN_EDGE_STRENGTH] (blank or low-contrast pages).
 * 4. Otsu threshold on the magnitude → binary edge map.
 * 5. Hough transform for lines (rho/theta, 1° × 1 px).
 * 6. Peak picking with Hough-space non-max suppression; split into
 *    near-horizontal (normal 60..120°) and near-vertical (normal
 *    0..30° or 150..180°) candidates.
 * 7. Every 2H × 2V combination is intersected into a quad, ordered with
 *    [EditMath.orderCorners], gated by area (15–98 % of the image),
 *    convexity and interior-angle sanity (30..150°).
 * 8. Score by edge support along the four sides (fraction of side
 *    samples within 2 px of an edge pixel); the best quad above
 *    [MIN_CONFIDENCE] wins, else `null`.
 *
 * The core runs on `IntArray` (ARGB, row-major) so it stays JVM-testable
 * with synthetic pages; the Bitmap/EXIF decode lives in `CapturePlugin`
 * (`decodeDownscaled`) and only feeds this object. Runs off the main
 * thread (the plugin wraps it in a daemon `Thread`).
 */
object CornerDetect {
  /** Minimum edge strength to even try Hough (blank/low-contrast gate). */
  const val MIN_EDGE_STRENGTH = 50.0

  /** Minimum mean side support to report a suggestion (0..1). */
  const val MIN_CONFIDENCE = 0.30

  /** Long edge of the downscaled decode used on-device (px). */
  const val TARGET_LONG_EDGE = 640

  data class SuggestResult(
    val quad: List<EditMath.NPoint>,
    val confidence: Double
  )

  internal data class HoughLine(val rho: Double, val thetaDeg: Double, val votes: Int)

  fun suggest(
    pixels: IntArray,
    w: Int,
    h: Int,
    roi: BooleanArray? = null,
    maxLines: Int = 8,
    parallelTolDeg: Double = 20.0,
    peakFloor: Double = 0.25
  ): SuggestResult? {
    if (w <= 0 || h <= 0 || pixels.size < w * h) return null
    if (w < 40 || h < 40) return null
    try {
      // The edge pipeline runs once here (it used to run twice: once
      // for the gate below and again inside quadCandidates on the same
      // pixels); the combos read the same masked edge map either way.
      val masked = maskedEdges(pixels, w, h, roi) ?: return null
      // R9b: the combo enumeration is shared with the paper-region
      // scorer, which re-scores every geometric quad instead of only
      // the max-support one (clutter lines often outvote a hand-held
      // sheet's soft edges).
      val ranked = quadCandidatesFromEdges(masked, w, h, maxLines, parallelTolDeg, peakFloor)
      return ranked.maxByOrNull { it.confidence }
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * Grayscale/blur/Sobel/Otsu edge map with the ROI mask applied, or
   * null when the strength/count gates fail. The single shared edge
   * computation: [suggest], [quadCandidates] and the paper-region
   * scorer all read the same arrays, so splitting the pipeline changes
   * no output (the ops ran redundantly on the same inputs before).
   *
   * R9b: an optional region of interest (e.g. the paper mask boundary
   * ring) focuses Hough on the sheet edges and hides the text interior
   * and the far background that drown the full-frame vote. Null keeps
   * the legacy full-frame behavior.
   */
  internal fun maskedEdges(
    pixels: IntArray,
    w: Int,
    h: Int,
    roi: BooleanArray?
  ): BooleanArray? {
    if (w <= 0 || h <= 0 || pixels.size < w * h) return null
    if (w < 40 || h < 40) return null
    val gray = toGrayscale(pixels, w, h)
    val blurred = gaussianBlur5(gray, w, h)
    val mag = sobelMagnitude(blurred, w, h)
    var maxMag = 0.0
    for (v in mag) if (v > maxMag) maxMag = v
    if (!maxMag.isFinite() || maxMag < MIN_EDGE_STRENGTH) return null
    val edges = otsuEdges(mag, w, h, maxMag)
    if (roi != null) {
      if (roi.size < w * h) return null
      for (i in edges.indices) if (!roi[i]) edges[i] = false
    }
    var edgeCount = 0
    for (e in edges) if (e) edgeCount++
    // Too few or nearly all edges: no usable lines.
    if (edgeCount < 100 || edgeCount > w * h * 0.5) return null
    return edges
  }

  /**
   * R9b: every Hough 2H x 2V quad passing the geometric gates, each with
   * its edge support as the confidence. [suggest] returns the max of
   * this list; the paper-region scorer re-scores all of them with
   * photometric terms instead.
   */
  internal fun quadCandidates(
    pixels: IntArray,
    w: Int,
    h: Int,
    roi: BooleanArray? = null,
    maxLines: Int = 8,
    parallelTolDeg: Double = 20.0,
    peakFloor: Double = 0.25
  ): List<SuggestResult> {
    if (w <= 0 || h <= 0 || pixels.size < w * h) return emptyList()
    if (w < 40 || h < 40) return emptyList()
    try {
      val edges = maskedEdges(pixels, w, h, roi) ?: return emptyList()
      return quadCandidatesFromEdges(edges, w, h, maxLines, parallelTolDeg, peakFloor)
    } catch (_: Exception) {
      return emptyList()
    }
  }

  /**
   * Hough line pairs over an already-masked edge map. Pure combo
   * enumeration: the same edge array yields the same quads as
   * [quadCandidates], so callers holding a shared edge map (the
   * paper-region scorer runs two line sets over one map) skip the
   * redundant grayscale/blur/Sobel passes without changing results.
   */
  internal fun quadCandidatesFromEdges(
    edges: BooleanArray,
    w: Int,
    h: Int,
    maxLines: Int = 8,
    parallelTolDeg: Double = 20.0,
    peakFloor: Double = 0.25
  ): List<SuggestResult> {
    if (w <= 0 || h <= 0 || edges.size < w * h) return emptyList()
    if (w < 40 || h < 40) return emptyList()
    try {
      // Same count gate quadCandidates always applied (re-checking an
      // already-gated map is a no-op, so sharing one map is exact).
      var edgeCount = 0
      for (e in edges) if (e) edgeCount++
      if (edgeCount < 100 || edgeCount > w * h * 0.5) return emptyList()
      val dbgH = PaperRegion.paperDebug()
      var tH = 0L
      if (dbgH) tH = System.nanoTime()
      val lines = houghLines(edges, w, h, peakFloor)
      if (dbgH) {
        println(
          "HOUGH-DBG edges=$edgeCount lines=${lines.size} " +
            "${"%.1f".format(java.util.Locale.US, (System.nanoTime() - tH) / 1e6)}"
        )
        tH = System.nanoTime()
      }
      if (lines.isEmpty()) return emptyList()
      val take = maxLines.coerceIn(4, 20)
      val horizontals = lines.filter { it.thetaDeg in 60.0..120.0 }.take(take)
      val verticals = lines.filter { it.thetaDeg <= 30.0 || it.thetaDeg >= 150.0 }.take(take)
      if (horizontals.size < 2 || verticals.size < 2) return emptyList()

      val out = mutableListOf<SuggestResult>()
      for (hi in horizontals.indices) {
        for (hj in hi + 1 until horizontals.size) {
          val h1 = horizontals[hi]
          val h2 = horizontals[hj]
          if (!nearParallel(h1.thetaDeg, h2.thetaDeg, parallelTolDeg)) continue
          if (lineSeparation(h1, h2, w, h) < 0.08 * minOf(w, h)) continue
          for (vi in verticals.indices) {
            for (vj in vi + 1 until verticals.size) {
              val v1 = verticals[vi]
              val v2 = verticals[vj]
              if (!nearParallel(v1.thetaDeg, v2.thetaDeg, parallelTolDeg)) continue
              if (lineSeparation(v1, v2, w, h) < 0.08 * minOf(w, h)) continue
              val quadPx = intersectQuad(h1, h2, v1, v2, w, h) ?: continue
              val norm = quadPx.map { EditMath.NPoint((it.first / (w - 1)).coerceIn(0.0, 1.0), (it.second / (h - 1)).coerceIn(0.0, 1.0)) }
              val ordered = try {
                EditMath.orderCorners(norm)
              } catch (_: Exception) {
                continue
              }
              if (!EditMath.isValidQuad(ordered)) continue
              if (!isConvex(ordered, w, h)) continue
              if (!anglesSane(ordered, w, h)) continue
              val area = EditMath.quadArea(ordered)
              if (!area.isFinite() || area < 0.15 || area > 0.98) continue
              val support = edgeSupport(ordered, edges, w, h)
              if (!support.isFinite() || support < MIN_CONFIDENCE) continue
              out.add(SuggestResult(ordered, support))
            }
          }
        }
      }
      if (dbgH) {
        println(
          "HOUGH-DBG combos=${out.size} " +
            "${"%.1f".format(java.util.Locale.US, (System.nanoTime() - tH) / 1e6)}"
        )
      }
      return out
    } catch (_: Exception) {
      return emptyList()
    }
  }

  /** Luma 0..255 from ARGB. */
  internal fun toGrayscale(pixels: IntArray, w: Int, h: Int): IntArray {
    val out = IntArray(w * h)
    for (i in 0 until w * h) {
      val c = pixels[i]
      val r = (c shr 16) and 0xFF
      val g = (c shr 8) and 0xFF
      val b = c and 0xFF
      out[i] = (299 * r + 587 * g + 114 * b) / 1000
    }
    return out
  }

  /**
   * 5x5 Gaussian, sigma ~1.0, kernel sum 159. Borders clamp.
   *
   * The clamped row bases are hoisted per output row and the interior
   * columns (x in 2..w-3, where every tap lands in-bounds) skip the
   * per-tap clamping branches; a 2 px border frame keeps the exact old
   * path. Integer taps and sums are unchanged, so the output is
   * bit-identical at ~2-3x the speed on large work images.
   */
  internal fun gaussianBlur5(gray: IntArray, w: Int, h: Int): IntArray {
    val k = intArrayOf(
      2, 4, 5, 4, 2,
      4, 9, 12, 9, 4,
      5, 12, 15, 12, 5,
      4, 9, 12, 9, 4,
      2, 4, 5, 4, 2
    )
    val out = IntArray(w * h)
    // Clamped source rows for dy in -2..2, hoisted per output row.
    val rows = IntArray(5)
    for (y in 0 until h) {
      for (dy in -2..2) {
        var yy = y + dy
        if (yy < 0) yy = 0 else if (yy >= h) yy = h - 1
        rows[dy + 2] = yy * w
      }
      val dst = y * w
      // Narrow frames have no interior: the exact clamped path below.
      val ix1 = minOf(2, w)
      val ix2 = maxOf(ix1, w - 2)
      for (x in 0 until ix1) out[dst + x] = blurTapClamped(gray, w, h, x, y, k)
      for (x in ix1 until ix2) {
        val r0 = rows[0]
        val r1 = rows[1]
        val r2 = rows[2]
        val r3 = rows[3]
        val r4 = rows[4]
        var acc = 0
        acc += gray[r0 + x - 2] * 2 + gray[r0 + x - 1] * 4 + gray[r0 + x] * 5 + gray[r0 + x + 1] * 4 + gray[r0 + x + 2] * 2
        acc += gray[r1 + x - 2] * 4 + gray[r1 + x - 1] * 9 + gray[r1 + x] * 12 + gray[r1 + x + 1] * 9 + gray[r1 + x + 2] * 4
        acc += gray[r2 + x - 2] * 5 + gray[r2 + x - 1] * 12 + gray[r2 + x] * 15 + gray[r2 + x + 1] * 12 + gray[r2 + x + 2] * 5
        acc += gray[r3 + x - 2] * 4 + gray[r3 + x - 1] * 9 + gray[r3 + x] * 12 + gray[r3 + x + 1] * 9 + gray[r3 + x + 2] * 4
        acc += gray[r4 + x - 2] * 2 + gray[r4 + x - 1] * 4 + gray[r4 + x] * 5 + gray[r4 + x + 1] * 4 + gray[r4 + x + 2] * 2
        out[dst + x] = acc / 159
      }
      for (x in ix2 until w) out[dst + x] = blurTapClamped(gray, w, h, x, y, k)
    }
    return out
  }

  /** Single clamped 5x5 tap: the legacy path for the 2 px border frame. */
  private fun blurTapClamped(gray: IntArray, w: Int, h: Int, x: Int, y: Int, k: IntArray): Int {
    var acc = 0
    var ki = 0
    for (dy in -2..2) {
      var yy = y + dy
      if (yy < 0) yy = 0 else if (yy >= h) yy = h - 1
      val base = yy * w
      for (dx in -2..2) {
        var xx = x + dx
        if (xx < 0) xx = 0 else if (xx >= w) xx = w - 1
        acc += gray[base + xx] * k[ki++]
      }
    }
    return acc / 159
  }

  internal fun sobelMagnitude(gray: IntArray, w: Int, h: Int): DoubleArray {
    val out = DoubleArray(w * h)
    for (y in 1 until h - 1) {
      // Hoisted row bases: the same taps without per-tap indexing.
      val r0 = (y - 1) * w
      val r1 = y * w
      val r2 = (y + 1) * w
      for (x in 1 until w - 1) {
        val gx = -gray[r0 + x - 1] + gray[r0 + x + 1] +
          -2 * gray[r1 + x - 1] + 2 * gray[r1 + x + 1] +
          -gray[r2 + x - 1] + gray[r2 + x + 1]
        val gy = -gray[r0 + x - 1] - 2 * gray[r0 + x] - gray[r0 + x + 1] +
          gray[r2 + x - 1] + 2 * gray[r2 + x] + gray[r2 + x + 1]
        // Flat neighborhoods stay exact zeros without the sqrt: smooth
        // paper covers most of a work image, and sqrt(0.0) == 0.0.
        out[r1 + x] = if (gx == 0 && gy == 0) 0.0 else sqrt((gx * gx + gy * gy).toDouble())
      }
    }
    return out
  }

  /** Otsu on the magnitude (256 bins); floor at 30 to suppress noise. */
  internal fun otsuEdges(mag: DoubleArray, w: Int, h: Int, maxMag: Double): BooleanArray {
    val bins = 256
    val hist = IntArray(bins)
    for (v in mag) {
      val b = ((v / maxMag) * (bins - 1)).toInt().coerceIn(0, bins - 1)
      hist[b]++
    }
    val total = (w * h).toDouble()
    var sumAll = 0.0
    for (b in 0 until bins) sumAll += b * hist[b]
    var sumB = 0.0
    var wB = 0.0
    var bestVar = -1.0
    var threshBin = 0
    for (b in 0 until bins) {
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
        threshBin = b
      }
    }
    var thresh = (threshBin.toDouble() / (bins - 1)) * maxMag
    if (thresh < 30.0) thresh = 30.0
    val out = BooleanArray(w * h)
    for (i in mag.indices) out[i] = mag[i] > thresh
    return out
  }

  internal fun houghLines(edges: BooleanArray, w: Int, h: Int, floorFrac: Double = 0.25): List<HoughLine> {
    val thetaBins = 180
    val diag = sqrt((w * w + h * h).toDouble())
    val rhoMax = diag
    val rhoBins = (2 * rhoMax + 1).toInt()
    val acc = IntArray(thetaBins * rhoBins)
    val cosT = DoubleArray(thetaBins) { cos(Math.toRadians(it.toDouble())) }
    val sinT = DoubleArray(thetaBins) { sin(Math.toRadians(it.toDouble())) }
    var maxVotes = 0
    for (y in 0 until h) {
      for (x in 0 until w) {
        if (!edges[y * w + x]) continue
        for (t in 0 until thetaBins) {
          val rho = x * cosT[t] + y * sinT[t]
          val r = (rho + rhoMax).toInt().coerceIn(0, rhoBins - 1)
          val idx = t * rhoBins + r
          val v = ++acc[idx]
          if (v > maxVotes) maxVotes = v
        }
      }
    }
    if (maxVotes < 30) return emptyList()
    // Peak picking with 5x5 (theta × rho) non-max suppression.
    data class Peak(val t: Int, val r: Int, val votes: Int)
    val peaks = mutableListOf<Peak>()
    // R9b: the vote floor travels as a parameter. Hand-held sheets hide
    // behind text and clutter peaks, so the region scorer digs deeper
    // (0.15); the legacy editor path keeps 0.25.
    val floor = floorFrac.coerceIn(0.05, 0.9)
    val thresh = maxOf((maxVotes * floor).toInt(), 30)
    for (t in 0 until thetaBins) {
      for (r in 0 until rhoBins) {
        val v = acc[t * rhoBins + r]
        if (v < thresh) continue
        var isMax = true
        for (dt in -2..2) {
          // Theta wraps around 180.
          val tt = (t + dt + thetaBins) % thetaBins
          for (dr in -2..2) {
            val rr = r + dr
            if (rr < 0 || rr >= rhoBins) continue
            if (tt == t && rr == r) continue
            if (acc[tt * rhoBins + rr] > v) {
              isMax = false
              break
            }
          }
          if (!isMax) break
        }
        if (isMax) peaks.add(Peak(t, r, v))
      }
    }
    return peaks.sortedByDescending { it.votes }.take(20).map {
      HoughLine(rho = it.r - rhoMax, thetaDeg = it.t.toDouble(), votes = it.votes)
    }
  }

  private fun nearParallel(aDeg: Double, bDeg: Double, tolDeg: Double): Boolean {
    var d = abs(aDeg - bDeg) % 180.0
    if (d > 90.0) d = 180.0 - d
    return d <= tolDeg
  }

  /** Approximate separation of two near-parallel lines (px). */
  private fun lineSeparation(a: HoughLine, b: HoughLine, w: Int, h: Int): Double {
    // For near-parallel normals the rho difference approximates the
    // perpendicular distance; correct the wrap for vertical lines.
    var dr = abs(a.rho - b.rho)
    // When thetas differ, project onto the mean normal.
    val meanTheta = Math.toRadians((a.thetaDeg + b.thetaDeg) / 2.0)
    // Rough correction: separation in image space scales with 1/cos(half-diff).
    val halfDiff = Math.toRadians(abs(a.thetaDeg - b.thetaDeg) / 2.0)
    val scale = cos(halfDiff).coerceAtLeast(0.5)
    dr /= scale
    // Clamp to the image diagonal so far-apart garbage still pairs.
    val diag = sqrt((w * w + h * h).toDouble())
    return dr.coerceAtMost(diag)
  }

  private fun intersect(
    a: HoughLine,
    b: HoughLine,
    w: Int,
    h: Int
  ): Pair<Double, Double>? {
    val t1 = Math.toRadians(a.thetaDeg)
    val t2 = Math.toRadians(b.thetaDeg)
    val c1 = cos(t1); val s1 = sin(t1)
    val c2 = cos(t2); val s2 = sin(t2)
    val det = c1 * s2 - c2 * s1
    if (abs(det) < 1e-6) return null
    val x = (a.rho * s2 - b.rho * s1) / det
    val y = (c1 * b.rho - c2 * a.rho) / det
    // Allow a small margin outside so border-touching pages survive.
    val m = 0.05 * minOf(w, h)
    if (x < -m || x > (w - 1) + m || y < -m || y > (h - 1) + m) return null
    return Pair(x.coerceIn(0.0, (w - 1).toDouble()), y.coerceIn(0.0, (h - 1).toDouble()))
  }

  private fun intersectQuad(
    h1: HoughLine,
    h2: HoughLine,
    v1: HoughLine,
    v2: HoughLine,
    w: Int,
    h: Int
  ): List<Pair<Double, Double>>? {
    val p1 = intersect(h1, v1, w, h) ?: return null
    val p2 = intersect(h1, v2, w, h) ?: return null
    val p3 = intersect(h2, v2, w, h) ?: return null
    val p4 = intersect(h2, v1, w, h) ?: return null
    return listOf(p1, p2, p3, p4)
  }

  /** Convex (all turns same sign) in pixel space. */
  internal fun isConvex(quad: List<EditMath.NPoint>, w: Int, h: Int): Boolean {
    if (quad.size != 4) return false
    var sign = 0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val c = quad[(i + 2) % 4]
      val abx = (b.x - a.x) * w
      val aby = (b.y - a.y) * h
      val bcx = (c.x - b.x) * w
      val bcy = (c.y - b.y) * h
      val cross = abx * bcy - aby * bcx
      val s = when {
        cross > 1e-9 -> 1
        cross < -1e-9 -> -1
        else -> 0
      }
      if (s == 0) return false
      if (sign == 0) sign = s
      else if (sign != s) return false
    }
    return true
  }

  /** Interior angles in pixel space within 30..150 degrees. */
  internal fun anglesSane(quad: List<EditMath.NPoint>, w: Int, h: Int): Boolean {
    if (quad.size != 4) return false
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val c = quad[(i + 2) % 4]
      val v1x = (a.x - b.x) * w
      val v1y = (a.y - b.y) * h
      val v2x = (c.x - b.x) * w
      val v2y = (c.y - b.y) * h
      val dot = v1x * v2x + v1y * v2y
      val n1 = sqrt(v1x * v1x + v1y * v1y)
      val n2 = sqrt(v2x * v2x + v2y * v2y)
      if (n1 < 1e-9 || n2 < 1e-9) return false
      val cosA = (dot / (n1 * n2)).coerceIn(-1.0, 1.0)
      val deg = Math.toDegrees(kotlin.math.acos(cosA))
      if (deg < 30.0 || deg > 150.0) return false
    }
    return true
  }

  /** Mean fraction of side samples within 2 px of an edge pixel. */
  internal fun edgeSupport(
    quad: List<EditMath.NPoint>,
    edges: BooleanArray,
    w: Int,
    h: Int
  ): Double {
    if (quad.size != 4) return 0.0
    val samplesPerSide = 60
    var hit = 0
    var total = 0
    for (s in 0 until 4) {
      val a = quad[s]
      val b = quad[(s + 1) % 4]
      val ax = a.x * (w - 1)
      val ay = a.y * (h - 1)
      val bx = b.x * (w - 1)
      val by = b.y * (h - 1)
      for (k in 0 until samplesPerSide) {
        val t = k.toDouble() / (samplesPerSide - 1)
        val x = (ax + (bx - ax) * t).toInt().coerceIn(0, w - 1)
        val y = (ay + (by - ay) * t).toInt().coerceIn(0, h - 1)
        var found = false
        for (dy in -2..2) {
          for (dx in -2..2) {
            val xx = x + dx
            val yy = y + dy
            if (xx < 0 || xx >= w || yy < 0 || yy >= h) continue
            if (edges[yy * w + xx]) {
              found = true
              break
            }
          }
          if (found) break
        }
        if (found) hit++
        total++
      }
    }
    return hit.toDouble() / total
  }
}
