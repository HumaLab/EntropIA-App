package app.tauri.capture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Gradient edge refinement (R9c S9b): tightens [PaperRegion]'s coarse
 * quad before the warp.
 *
 * The photometric region quad is loose by construction (morphology +
 * hull extremes): on real desk photos its sides sit centimetres off the
 * sheet, and a thumb holding the margin pulls a whole side over the
 * hand. This object re-fits every side as a straight line at ~1600 px
 * long edge:
 *
 * - along each side, stations every 2 px search the luma profile on the
 *   side normal within ±[BAND_FRACTION] of the long edge for the
 *   strongest 1-px gradient step;
 * - a station is kept only when the strongest step is a SINGLE step
 *   (texture veto: text strokes pile several comparable peaks within
 *   ±[TEXTURE_WINDOW] px), the inside window ([PROBE_FRACTION] further
 *   inside) is uniformly bright/low-chroma paper, and the outside is
 *   not skin ([isSkinPixel], classic YCbCr box) with a luma step across
 *   the edge; skin-adjacent stations are DROPPED, so an occluded side is
 *   fitted on its clean part and extrapolated across the hand — the
 *   thumb is excluded instead of cut;
 * - each side is a deterministic-seed RANSAC line over its kept points
 *   (total-least-squares refit on the inliers); adjacent intersections
 *   are the new corners.
 *
 * The refinement wins only when it improves the edge-support score over
 * the coarse quad ([CornerDetect.edgeSupport] on the work edge map) and
 * every corner shifts at most [MAX_SHIFT_FRACTION] of the long edge;
 * otherwise null (the caller keeps the coarse quad). Candidates are the
 * full four-line set plus the four drop-one mixes (a corrupt side, e.g.
 * locked onto keyboard clutter, must not nuke the three good sides);
 * the best support gain wins, if any.
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major), no new dependencies, so it
 * stays JVM-testable like `PaperRegion`. Normalized quads in and out.
 */
object EdgeRefine {
  /** Working size: long edge after downscaling (px). */
  const val TARGET_LONG_EDGE = 1600

  /** Normal search band per side, as a fraction of the long edge. */
  const val BAND_FRACTION = 0.03

  /** Inside/outside probe distance, as a fraction of the long edge. */
  const val PROBE_FRACTION = 0.008

  /** Minimum kept edge points per side (fewer = keep the coarse side). */
  const val MIN_CLEAN_STATIONS = 12

  /** Chroma cap for paper: max(R,G,B) - min(R,G,B) <= this (0-255). */
  const val PAPER_SAT_MAX = 70

  /** Minimum inside/outside luma step for a kept edge point (0-255). */
  const val MIN_EDGE_STEP = 12.0

  /** Half-width of the texture-veto profile window (px at work scale). */
  const val TEXTURE_WINDOW = 16.0

  /** Maximum luma variance of the inside paper window (0-255²). */
  const val MAX_INSIDE_VARIANCE = 800.0

  /** Maximum corner shift vs the coarse quad, fraction of long edge. */
  /**
   * Maximum corner shift vs the coarse quad, fraction of long edge.
   * R9c calibration on the three field photos: genuine tightenings move
   * up to ~5 % (o2: 4.7 %, support +0.13, thumb gone in the verified
   * output). Larger jumps need the paper-consistency veto in
   * [AutoCorrect] to tell a fix from clutter lock-on (o3: 7.6 % onto a
   * keyboard row, support +0.11 but Carta-snapped vs the coarse √2).
   */
  const val MAX_SHIFT_FRACTION = 0.06

  /**
   * Skin-tone chroma box in YCbCr (the classic Chai–Ngan ranges):
   * Cb in [77, 127], Cr in [133, 173]. Neutral gray falls outside
   * (Cb = Cr = 128 misses both edges), lit and shadowed hand skin from
   * the R9c field photos falls inside.
   */
  fun isSkinPixel(r: Int, g: Int, b: Int): Boolean {
    val cb = 128.0 - 0.168736 * r - 0.331264 * g + 0.5 * b
    val cr = 128.0 + 0.5 * r - 0.418688 * g - 0.081312 * b
    return cb in 77.0..127.0 && cr in 133.0..173.0
  }

  fun refine(
    pixels: IntArray,
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>
  ): List<EditMath.NPoint>? {
    if (w <= 0 || h <= 0 || pixels.size < w * h) return null
    if (!EditMath.isValidQuad(quad)) return null
    try {
      val dbg = PaperRegion.paperDebug()
      var tDbg = System.nanoTime()
      fun mark(stage: String) {
        if (!dbg) return
        val now = System.nanoTime()
        println("REFINE-DBG $stage ${"%.1f".format(java.util.Locale.US, (now - tDbg) / 1e6)}")
        tDbg = now
      }
      val longEdge = max(w, h)
      val scale = if (longEdge > TARGET_LONG_EDGE) TARGET_LONG_EDGE.toDouble() / longEdge else 1.0
      val dw = max(1, (w * scale).roundToInt())
      val dh = max(1, (h * scale).roundToInt())
      if (dw < 40 || dh < 40) return null
      // At full scale the source pixels are read-only below: use them
      // in place instead of copying ~2M ints.
      val work = if (scale == 1.0) pixels else downscaleBox(pixels, w, h, dw, dh)
      val n = dw * dh
      val luma = IntArray(n)
      for (i in 0 until n) {
        val c = work[i]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        luma[i] = (299 * r + 587 * g + 114 * b) / 1000
      }
      // Skin/saturation are probed at a few ten thousand taps near the
      // quad sides: computing them lazily from `work` (same formulas,
      // memoized per pixel) skips the float chroma math and the extra
      // full-frame arrays for the ~2M untouched pixels. Identical
      // values wherever probed.
      val skinCache = ByteArray(n)
      fun isSkinAt(i: Int): Boolean {
        val c = skinCache[i]
        if (c != 0.toByte()) return c == 2.toByte()
        val p = work[i]
        val yes = isSkinPixel((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
        skinCache[i] = if (yes) 2 else 1
        return yes
      }
      fun satAt(i: Int): Int {
        val p = work[i]
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return max(r, max(g, b)) - min(r, min(g, b))
      }
      val paperThresh = PaperRegion.otsu(luma)
      mark("precompute")
      val edges = PaperRegion.sobelEdges(luma, dw, dh)
      mark("edges")
      val baseSupport = CornerDetect.edgeSupport(quad, edges, dw, dh)
      if (!baseSupport.isFinite()) return null

      val band = max(4.0, BAND_FRACTION * max(dw, dh))
      val probe = max(4.0, PROBE_FRACTION * max(dw, dh)).roundToInt()
      var cx = 0.0
      var cy = 0.0
      for (p in quad) {
        cx += p.x * (dw - 1)
        cy += p.y * (dh - 1)
      }
      cx /= 4.0
      cy /= 4.0

      val refined = arrayOfNulls<FitLine>(4)
      for (s in 0 until 4) {
        val a = quad[s]
        val b = quad[(s + 1) % 4]
        val ax = a.x * (dw - 1)
        val ay = a.y * (dh - 1)
        val bx = b.x * (dw - 1)
        val by = b.y * (dh - 1)
        val ex = bx - ax
        val ey = by - ay
        val sideLen = sqrt(ex * ex + ey * ey)
        if (!(sideLen > 1e-9)) return null
        val ux = ex / sideLen
        val uy = ey / sideLen
        // Outward normal: away from the quad centroid at mid-side.
        var nx = uy
        var ny = -ux
        val mx = (ax + bx) / 2
        val my = (ay + by) / 2
        if ((mx + nx - cx) * (mx - cx) + (my + ny - cy) * (my - cy) < 0) {
          nx = -nx
          ny = -ny
        }
        val kept = mutableListOf<Pair<Double, Double>>()
        val steps = max(2, (sideLen / 2.0).roundToInt())
        // Luma step 1 px apart along the side normal at offset d
        // (-1 when the taps leave the frame).
        fun stepAt(bx: Double, by: Double, d: Double): Double {
          val x0 = (bx + nx * (d - 1)).roundToInt()
          val y0 = (by + ny * (d - 1)).roundToInt()
          val x1 = (bx + nx * (d + 1)).roundToInt()
          val y1 = (by + ny * (d + 1)).roundToInt()
          if (x0 !in 0 until dw || y0 !in 0 until dh || x1 !in 0 until dw || y1 !in 0 until dh) return -1.0
          return abs(luma[y1 * dw + x1] - luma[y0 * dw + x0]).toDouble()
        }
        for (k in 0..steps) {
          val t = k.toDouble() / steps
          val sx = ax + ex * t
          val sy = ay + ey * t
          // Strongest 1-px luma step along the normal within ±band.
          var bestT = 0.0
          var bestResp = -1.0
          var ti = -band
          while (ti <= band) {
            val resp = stepAt(sx, sy, ti)
            if (resp > bestResp) {
              bestResp = resp
              bestT = ti
            }
            ti += 1.0
          }
          if (bestResp < MIN_EDGE_STEP) continue
          // Texture veto: a true sheet edge is a SINGLE step; text
          // strokes pile several comparable peaks within ±16 px. Keep
          // the station only with at most one companion peak (an ink
          // line hugging the edge).
          val peakFloor = max(30.0, 0.5 * bestResp)
          var companions = 0
          var pd = bestT - TEXTURE_WINDOW
          while (pd <= bestT + TEXTURE_WINDOW) {
            if (abs(pd - bestT) > 2.0) {
              val r = stepAt(sx, sy, pd)
              if (r >= peakFloor && r >= stepAt(sx, sy, pd - 2) && r >= stepAt(sx, sy, pd - 1) &&
                r >= stepAt(sx, sy, pd + 1) && r >= stepAt(sx, sy, pd + 2)
              ) companions++
            }
            pd += 1.0
          }
          if (companions > 1) continue
          // Inside window: uniformly paper. An ink stroke inside the
          // window means the station sits on text, not the sheet edge.
          var inPaper = 0
          var inSum = 0.0
          var inSq = 0.0
          var inOk = true
          var id = bestT - probe - 4.0
          while (id <= bestT - probe + 4.0) {
            val x = (sx + nx * id).roundToInt()
            val y = (sy + ny * id).roundToInt()
            if (x !in 0 until dw || y !in 0 until dh) {
              inOk = false
              break
            }
            val i = y * dw + x
            val v = luma[i].toDouble()
            if (luma[i] > paperThresh && satAt(i) <= PAPER_SAT_MAX) inPaper++
            inSum += v
            inSq += v * v
            id += 1.0
          }
          if (!inOk || inPaper < 7) continue
          val inMean = inSum / 9.0
          if (inSq / 9.0 - inMean * inMean > MAX_INSIDE_VARIANCE) continue
          // Outside the sheet: skin means occlusion (drop the station,
          // the clean part of the side carries the fit); past the frame
          // border there is nothing to check against.
          var outSkin = false
          var outSum = 0.0
          var outN = 0
          var outBounded = true
          var od = bestT + probe - 4.0
          while (od <= bestT + probe + 4.0) {
            val x = (sx + nx * od).roundToInt()
            val y = (sy + ny * od).roundToInt()
            if (x !in 0 until dw || y !in 0 until dh) {
              outBounded = false
              break
            }
            val oi = y * dw + x
            if (isSkinAt(oi)) {
              outSkin = true
              break
            }
            outSum += luma[oi]
            outN++
            od += 1.0
          }
          if (outSkin) continue
          if (outBounded && (outN == 0 || inMean - outSum / outN < MIN_EDGE_STEP)) continue
          kept.add(Pair(sx + nx * bestT, sy + ny * bestT))
        }
        // A side without enough clean stations keeps its coarse line:
        // the drop-one mixes below can still use the other three sides.
        // (kept.size also covers the hopeless side: no line, no mixes
        // through it.)
        if (kept.size >= MIN_CLEAN_STATIONS) {
          ransacLine(kept, max(dw, dh))?.let { refined[s] = it }
        }
        mark("side$s kept=${kept.size}")
      }
      mark("stations")
      // Coarse lines through the quad corners (point + unit direction).
      val coarseLines = (0 until 4).map { s ->
        val a = quad[s]
        val b = quad[(s + 1) % 4]
        val ax = a.x * (dw - 1)
        val ay = a.y * (dh - 1)
        val ex = b.x * (dw - 1) - ax
        val ey = b.y * (dh - 1) - ay
        val len = sqrt(ex * ex + ey * ey)
        if (!(len > 1e-9)) return null
        FitLine(ax, ay, ex / len, ey / len)
      }
      // Adjacent-line intersections are the refined corners.
      fun intersect(l1: FitLine, l2: FitLine): Pair<Double, Double>? {
        val a11 = l1.dx
        val a12 = -l2.dx
        val a21 = l1.dy
        val a22 = -l2.dy
        val d = a11 * a22 - a12 * a21
        if (abs(d) < 1e-9) return null
        val rhsx = l2.px - l1.px
        val rhsy = l2.py - l1.py
        val t = (rhsx * a22 - a12 * rhsy) / d
        return Pair(l1.px + t * l1.dx, l1.py + t * l1.dy)
      }
      // Candidate line sets: the full refined set plus the four
      // drop-one mixes (a corrupt side, e.g. locked onto keyboard
      // clutter, must not nuke the three good sides). Every candidate
      // passes the same gates vs the coarse quad; the best support gain
      // wins, if any.
      var best: List<EditMath.NPoint>? = null
      var bestGain = 1e-9
      fun consider(lines: List<FitLine>) {
        val corners = mutableListOf<EditMath.NPoint>()
        for (s in 0 until 4) {
          val p = intersect(lines[s], lines[(s + 1) % 4]) ?: return
          corners.add(
            EditMath.NPoint(
              (p.first / (dw - 1)).coerceIn(0.0, 1.0),
              (p.second / (dh - 1)).coerceIn(0.0, 1.0)
            )
          )
        }
        val cand = try {
          EditMath.orderCorners(corners)
        } catch (_: Exception) {
          return
        }
        if (!EditMath.isValidQuad(cand)) return
        if (!CornerDetect.isConvex(cand, 1000, 1000)) return
        if (!CornerDetect.anglesSane(cand, 1000, 1000)) return
        val area = EditMath.quadArea(cand)
        if (!area.isFinite() || area < 0.15 || area > 0.95) return
        var worst = 0.0
        for (i in 0 until 4) {
          val dx = (cand[i].x - quad[i].x) * (dw - 1)
          val dy = (cand[i].y - quad[i].y) * (dh - 1)
          worst = max(worst, sqrt(dx * dx + dy * dy) / max(dw, dh))
        }
        if (!(worst <= MAX_SHIFT_FRACTION)) return
        val after = CornerDetect.edgeSupport(cand, edges, dw, dh)
        if (!after.isFinite() || after <= baseSupport + bestGain) return
        best = cand
        bestGain = after - baseSupport
      }
      val full = (0 until 4).map { refined[it] }
      if (full.all { it != null }) consider(full.filterNotNull())
      for (drop in 0 until 4) {
        val mix = (0 until 4).map { s -> if (s == drop) coarseLines[s] else refined[s] }
        if (mix.any { it == null }) continue
        consider(mix.filterNotNull())
      }
      return best
    } catch (_: Exception) {
      return null
    }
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

  private data class FitLine(val px: Double, val py: Double, val dx: Double, val dy: Double)

  private fun tlsFit(pts: List<Pair<Double, Double>>): FitLine? {
    if (pts.size < 2) return null
    var mx = 0.0
    var my = 0.0
    for (p in pts) {
      mx += p.first
      my += p.second
    }
    mx /= pts.size
    my /= pts.size
    var sxx = 0.0
    var sxy = 0.0
    var syy = 0.0
    for (p in pts) {
      val dx = p.first - mx
      val dy = p.second - my
      sxx += dx * dx
      sxy += dx * dy
      syy += dy * dy
    }
    val trace = sxx + syy
    val det = sxx * syy - sxy * sxy
    val disc = sqrt(max(0.0, trace * trace / 4 - det))
    val l1 = trace / 2 + disc
    var dx = sxy
    var dy = l1 - sxx
    if (dx * dx + dy * dy < 1e-9) {
      dx = l1 - syy
      dy = sxy
    }
    if (dx * dx + dy * dy < 1e-9) return null
    val n = sqrt(dx * dx + dy * dy)
    return FitLine(mx, my, dx / n, dy / n)
  }

  /**
   * Deterministic-seed RANSAC line (the seed is fixed so runs and tests
   * reproduce): 200 pairs, consensus within [tolPx], TLS refit on the
   * inliers. Null when no consensus of [MIN_CLEAN_STATIONS] forms.
   */
  private fun ransacLine(pts: List<Pair<Double, Double>>, longEdge: Int): FitLine? {
    if (pts.size < MIN_CLEAN_STATIONS) return null
    val tolPx = max(2.0, 0.0025 * longEdge)
    var seed = 246813579L
    fun rnd(bound: Int): Int {
      seed = (seed * 1103515245 + 12345) and 0x7fffffff
      return (seed % bound).toInt()
    }
    var bestA = 0.0
    var bestB = 0.0
    var bestC = 0.0
    var bestIn = 0
    repeat(200) {
      val i = rnd(pts.size)
      var j = rnd(pts.size)
      if (i == j) return@repeat
      val ax = pts[i].first
      val ay = pts[i].second
      val bx = pts[j].first
      val by = pts[j].second
      val dx = bx - ax
      val dy = by - ay
      val len = sqrt(dx * dx + dy * dy)
      if (!(len > 8.0)) return@repeat
      val nx = -dy / len
      val ny = dx / len
      val c = nx * ax + ny * ay
      var n = 0
      for (p in pts) {
        if (abs(nx * p.first + ny * p.second - c) <= tolPx) n++
      }
      if (n > bestIn) {
        bestIn = n
        bestA = nx
        bestB = ny
        bestC = c
      }
    }
    if (bestIn < MIN_CLEAN_STATIONS) return null
    val inliers = pts.filter { abs(bestA * it.first + bestB * it.second - bestC) <= tolPx }
    if (inliers.size < MIN_CLEAN_STATIONS) return null
    return tlsFit(inliers)
  }
}
