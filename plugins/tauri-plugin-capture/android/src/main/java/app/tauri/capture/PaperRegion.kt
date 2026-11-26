package app.tauri.capture

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Paper-region detector (R9b S9a): finds a sheet of paper directly by its
 * photometry instead of its edges.
 *
 * `CornerDetect` (Hough line pairs) fails on real desk photos: clutter
 * throws dozens of strong lines while the page edges are soft shadows,
 * so no 2H x 2V combination survives. This detector scores PAPER pixels
 * instead — high luminance (Otsu on luma) with low chroma (max-min RGB
 * cap) — closes the text holes morphologically, takes the largest
 * connected component (15-95 % of the frame, never touching all four
 * borders), hulls it and reduces the hull to 4 corners via its diagonal
 * extremes (robust to a hand covering a margin: skin is darker and more
 * chromatic than paper, so it never joins the component; the notch it
 * leaves does not move the diagonal extremes unless it eats a corner).
 *
 * Pure Kotlin on `IntArray` (ARGB, row-major), no new dependencies, so it
 * stays JVM-testable like `CornerDetect`. Runs on an internal ~640 px
 * downscale; the returned quad is normalized [0, 1] and therefore
 * scale-free.
 */
object PaperRegion {
  /** Internal working size: long edge after downscaling (px). */
  const val DOWNSCALE_LONG_EDGE = 640

  /** Chroma cap for paper: max(R,G,B) - min(R,G,B) <= this (0-255). */
  const val SAT_MAX = 70

  /**
   * Morphology radii: the close fills 2-3 px text strokes without
   * bridging the sheet to nearby bright clutter (white cables, key
   * labels, neighbouring pages); the wider open then drops the thin
   * bright tendrils a close still grows. A 9x9 close was tried first:
   * on real desks it solidified keyboard speckle into mask, throwing a
   * hull extreme onto the laptop (field calibration p1).
   */
  const val CLOSE_RADIUS = 2
  const val OPEN_RADIUS = 3

  /** Accepted component area as a fraction of the working image. */
  const val MIN_COMPONENT_FRACTION = 0.15
  const val MAX_COMPONENT_FRACTION = 0.95

  /** Minimum inside/outside mean-luma gap (0-255) to accept paper. */
  const val MIN_CONTRAST_GAP = 25.0

  /** Dark-text threshold derived from the paper gate (text ink is much
   * darker than paper; hand skin usually lands here too). */
  const val TEXT_DARK_MARGIN = 30.0

  /** Half-width of the boundary ring (px on the working downscale). */
  const val RING_RADIUS = 10

  /**
   * Debug flag (tests only): when the `entropia.paperDebug` system
   * property is "1", [detect] prints per-sub-stage milliseconds to
   * stdout. Off by default; production never sets the property.
   */
  internal fun paperDebug(): Boolean =
    try {
      System.getProperty("entropia.paperDebug") == "1" ||
        System.getenv("ENTROPIA_PAPER_DEBUG") == "1"
    } catch (_: Exception) {
      false
    }

  fun detect(pixels: IntArray, w: Int, h: Int): CornerDetect.SuggestResult? {
    if (w <= 0 || h <= 0 || pixels.size < w * h) return null
    if (w < 40 || h < 40) return null
    try {
      val dbg = paperDebug()
      var tDbg = System.nanoTime()
      fun mark(stage: String) {
        if (!dbg) return
        val now = System.nanoTime()
        println("PAPER-DBG $stage ${"%.1f".format(java.util.Locale.US, (now - tDbg) / 1e6)}")
        tDbg = now
      }
      val (dw, dh, work) = downscale(pixels, w, h)
      if (dw < 40 || dh < 40 || work.size < dw * dh) return null
      val n = dw * dh
      val luma = IntArray(n)
      val sat = IntArray(n)
      for (i in 0 until n) {
        val c = work[i]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        luma[i] = (299 * r + 587 * g + 114 * b) / 1000
        sat[i] = max(r, max(g, b)) - min(r, min(g, b))
      }
      val thresh = otsu(luma)
      // Otsu on a blank frame lands mid-scale with no separation: the
      // empty-masks below already reject it, but bail early when the
      // frame carries no usable dynamic range at all.
      var lo = 255
      var hi = 0
      for (v in luma) {
        if (v < lo) lo = v
        if (v > hi) hi = v
      }
      if (hi - lo < 12) return null
      var mask = BooleanArray(n) { i -> luma[i] > thresh && sat[i] <= SAT_MAX }
      var count = 0
      for (m in mask) if (m) count++
      if (count == 0 || count.toDouble() / n > MAX_COMPONENT_FRACTION) return null
      mark("luma-otsu-mask")
      mask = close(mask, dw, dh, CLOSE_RADIUS)
      mark("close")
      mask = open(mask, dw, dh, OPEN_RADIUS)
      mark("open")
      val comp = largestComponent(mask, dw, dh) ?: return null
      mark("largest-component")
      val frac = comp.area.toDouble() / n
      if (frac < MIN_COMPONENT_FRACTION || frac > MAX_COMPONENT_FRACTION) return null
      if (comp.touchesTop && comp.touchesBottom && comp.touchesLeft && comp.touchesRight) return null
      val hull = convexHull(comp.points, dw, dh) ?: return null
      mark("hull")
      if (hull.size < 4) return null
      // Edge map for support scoring (same blur/Sobel/Otsu chain as
      // CornerDetect so the numbers are comparable), restricted to a
      // ring around the mask boundary: support then counts sheet-edge
      // pixels, not text columns. Text strokes live inside the mask;
      // a quad following them (a shrunk Hough quad) finds no edges in
      // the ring and dies at the support floor, while the sheet sides
      // on the boundary score high.
      //
      // The blur/Sobel/Otsu prefix runs ONCE here and feeds the ring
      // scorer plus both Hough candidate sets below (they used to
      // recompute it from the same `work` pixels, twice more): same
      // inputs through the same functions, so every array below is
      // identical to before, only computed once.
      val blurredShared = CornerDetect.gaussianBlur5(luma, dw, dh)
      val magShared = CornerDetect.sobelMagnitude(blurredShared, dw, dh)
      var maxMagShared = 0.0
      for (v in magShared) if (v > maxMagShared) maxMagShared = v
      val edgesFull = if (!maxMagShared.isFinite() || maxMagShared < CornerDetect.MIN_EDGE_STRENGTH) {
        BooleanArray(dw * dh)
      } else {
        CornerDetect.otsuEdges(magShared, dw, dh, maxMagShared)
      }
      mark("edges-shared")
      val ringAll = boundaryRing(mask, dw, dh, RING_RADIUS)
      mark("ring")
      val ringEdges = BooleanArray(n) { i -> edgesFull[i] && ringAll[i] }
      val darkThresh = max(thresh - TEXT_DARK_MARGIN, 50.0)
      // Candidate A: hull diagonal extremes (robust to a hand notch on
      // an edge, fragile to bright tendrils outside the sheet).
      var best: CornerDetect.SuggestResult? = null
      var bestScore = 0.0
      var dbgConsiders = 0
      var dbgAsymNs = 0L
      var dbgMeansNs = 0L
      fun textAsymmetry(quad: List<EditMath.NPoint>): Double {
        // Each sheet side has text on the inside band only: a text-column
        // edge has text on both bands, a desk/clutter edge on neither.
        // "Text" means dark pixels (ink) WITH high variance (strokes
        // over paper): uniform dark (shadow, shelf, hand) or uniform
        // bright (desk, margin) is not text. R9c S9b: probed at five
        // depths (up to ~7.5 % of the width) so wide margins and footnote
        // insets still catch the text block — with only shallow probes a
        // text-column line scores "text inside only" while the true
        // sheet side, margin-clean at every shallow depth, scores as
        // desk and loses. Averaged over the four sides this separates
        // sheet quads from text-block and desk quads even when edge
        // support ties.
        if (quad.size != 4) return 0.0
        var cx = 0.0
        var cy = 0.0
        for (p in quad) {
          cx += p.x
          cy += p.y
        }
        cx /= 4.0
        cy /= 4.0
        var acc = 0.0
        for (s in 0 until 4) {
          val a = quad[s]
          val b = quad[(s + 1) % 4]
          val ax = a.x * (dw - 1)
          val ay = a.y * (dh - 1)
          val bx = b.x * (dw - 1)
          val by = b.y * (dh - 1)
          var vx = cx * (dw - 1) - (ax + bx) / 2
          var vy = cy * (dh - 1) - (ay + by) / 2
          val vlen = sqrt(vx * vx + vy * vy)
          if (!(vlen > 1e-9)) continue
          vx /= vlen
          vy /= vlen
          var insideText = false
          var outsideText = false
          for (depth in intArrayOf(8, 16, 24, 32, 48)) {
            var inDark = 0
            var inN = 0
            var inSum = 0L
            var inSq = 0L
            var outDark = 0
            var outN = 0
            var outSum = 0L
            var outSq = 0L
            val samples = 40
            // Per-sample band centers hoisted out of the 5x5 taps (same
            // left-associative order, so identical doubles); each row
            // clamps once instead of per tap.
            val stepX = vx * depth
            val stepY = vy * depth
            for (k in 0 until samples) {
              val t = k.toDouble() / (samples - 1)
              val px = ax + (bx - ax) * t
              val py = ay + (by - ay) * t
              val inCx = px + stepX
              val inCy = py + stepY
              val outCx = px - stepX
              val outCy = py - stepY
              for (dy in -2..2) {
                var iy = (inCy + dy).roundToInt()
                if (iy < 0) iy = 0 else if (iy >= dh) iy = dh - 1
                val inRow = iy * dw
                var oy = (outCy + dy).roundToInt()
                if (oy < 0) oy = 0 else if (oy >= dh) oy = dh - 1
                val outRow = oy * dw
                for (dx in -2..2) {
                  var ix = (inCx + dx).roundToInt()
                  if (ix < 0) ix = 0 else if (ix >= dw) ix = dw - 1
                  var v = luma[inRow + ix]
                  if (v < darkThresh) inDark++
                  inN++
                  inSum += v
                  inSq += v.toLong() * v
                  ix = (outCx + dx).roundToInt()
                  if (ix < 0) ix = 0 else if (ix >= dw) ix = dw - 1
                  v = luma[outRow + ix]
                  if (v < darkThresh) outDark++
                  outN++
                  outSum += v
                  outSq += v.toLong() * v
                }
              }
            }
            if (inN > 0) {
              val frac = inDark.toDouble() / inN
              val mean = inSum.toDouble() / inN
              val variance = inSq.toDouble() / inN - mean * mean
              if (frac in 0.03..0.50 && variance > 700.0) insideText = true
            }
            if (outN > 0) {
              val frac = outDark.toDouble() / outN
              val mean = outSum.toDouble() / outN
              val variance = outSq.toDouble() / outN - mean * mean
              if (frac in 0.03..0.50 && variance > 700.0) outsideText = true
            }
          }
          acc += when {
            insideText && !outsideText -> 1.0
            insideText -> 0.55
            else -> 0.35
          }
        }
        return acc / 4.0
      }
      fun consider(quad: List<EditMath.NPoint>): Boolean {
        if (!EditMath.isValidQuad(quad)) return false
        if (!CornerDetect.isConvex(quad, 1000, 1000)) return false
        if (!CornerDetect.anglesSane(quad, 1000, 1000)) return false
        val unitArea = EditMath.quadArea(quad)
        if (!unitArea.isFinite() || unitArea < 0.15 || unitArea > 0.98) return false
        // Corners as a soft term, not a hard gate: a hard 3x3-mean gate
        // is a knife edge on real sheet boundaries (half the window is
        // dark background) and mass-rejects good Hough quads. Pure
        // clutter quads (no bright corner at all) still die early.
        var brightCorners = 0
        for (p in quad) {
          val cx = (p.x * (dw - 1)).roundToInt().coerceIn(0, dw - 1)
          val cy = (p.y * (dh - 1)).roundToInt().coerceIn(0, dh - 1)
          var sum = 0L
          for (dy in -1..1) {
            for (dx in -1..1) {
              sum += luma[(cy + dy).coerceIn(0, dh - 1) * dw + (cx + dx).coerceIn(0, dw - 1)]
            }
          }
          if (sum.toDouble() / 9 > thresh) brightCorners++
        }
        if (brightCorners == 0) return false
        val cornerTerm = 0.6 + 0.4 * (brightCorners.toDouble() / 4.0)
        val quadAreaPx = unitArea * (dw - 1) * (dh - 1)
        if (!quadAreaPx.isFinite() || quadAreaPx <= 0.0) return false
        val fill = (comp.area.toDouble() / quadAreaPx).coerceIn(0.0, 1.0)
        // Support before the costlier photometric terms: sides off any
        // luminance edge cannot be sheet sides.
        val support = CornerDetect.edgeSupport(quad, ringEdges, dw, dh)
        if (!support.isFinite() || support < 0.25) return false
        // Branch-and-bound: the final score can only shrink from here
        // (contrast <= 1, asymmetry multiplier <= 1), so a candidate
        // whose ceiling cannot beat the winner skips the full-frame
        // means and the text asymmetry with no output change: it could
        // never replace `best` (`score > bestScore` would be false).
        // The return value is unread (callers ignore it); only
        // `best`/`bestScore` are observable.
        if (best != null && (0.5 * support + 0.3 * fill + 0.2) * cornerTerm <= bestScore) return false
        if (dbg) dbgConsiders++
        var tMeans = 0L
        if (dbg) tMeans = System.nanoTime()
        val (meanIn, meanOut) = insideOutsideMeans(luma, dw, dh, quad)
        if (dbg) dbgMeansNs += System.nanoTime() - tMeans
        val gap = meanIn - meanOut
        if (!gap.isFinite() || gap < MIN_CONTRAST_GAP) return false
        val contrastNorm = ((gap - MIN_CONTRAST_GAP) / 100.0).coerceIn(0.0, 1.0)
        // Same ceiling with the contrast known: the asymmetry
        // multiplier peaks at 1.0, so no text scan can save this quad.
        if (best != null &&
          (0.5 * support + 0.3 * fill + 0.2 * (0.5 + 0.5 * contrastNorm)) * cornerTerm <= bestScore
        ) return false
        // Edge support leads: the sheet sides lie on long luminance
        // steps, while clutter quads cross texture without coherent
        // edges. Fill and contrast keep tiny/sloppy quads out; the text
        // asymmetry prefers sheet sides (text inside only) over
        // text-column sides (text both sides) and desk sides (no text).
        var tAsym = 0L
        if (dbg) tAsym = System.nanoTime()
        val asym = textAsymmetry(quad)
        if (dbg) dbgAsymNs += System.nanoTime() - tAsym
        val score = (0.5 * support + 0.3 * fill + 0.2 * (0.5 + 0.5 * contrastNorm)) *
          (0.65 + 0.35 * asym) * cornerTerm
        if (!score.isFinite()) return false
        if (best == null || score > bestScore) {
          best = CornerDetect.SuggestResult(quad, score)
          bestScore = score
        }
        return true
      }
      val cornersPx = quadFromHull(hull)
      mark("candA-prep")
      if (cornersPx != null) {
        val norm = cornersPx.map {
          EditMath.NPoint(
            (it.first.toDouble() / (dw - 1)).coerceIn(0.0, 1.0),
            (it.second.toDouble() / (dh - 1)).coerceIn(0.0, 1.0)
          )
        }
        try {
          consider(EditMath.orderCorners(norm))
        } catch (_: Exception) {
        }
      }
      // Candidate B: EVERY Hough quad in a ring around the mask
      // boundary. The ring hides the text interior and the far
      // background that drown the full-frame Hough vote; all geometric
      // quads compete below instead of only the max-support one, since
      // clutter lines often outvote the sheet's soft edges. Reads the
      // shared edge map (masked here) instead of recomputing the chain.
      mark("candA")
      try {
        val ringMasked = edgesFull.copyOf()
        for (i in ringMasked.indices) if (!ringAll[i]) ringMasked[i] = false
        val cands = CornerDetect.quadCandidatesFromEdges(ringMasked, dw, dh, 14, 30.0, 0.2)
        for (cand in cands) {
          if (cand.confidence < 0.45) continue
          consider(cand.quad)
        }
      } catch (_: Exception) {
      }
      mark("candB")
      // Candidate C: EVERY full-frame Hough quad with deeper line
      // lists. The legacy top-8 cut plus the max-support argmax drop
      // true sheet sides (field calibration p1: the right edge ranks
      // ~10th behind text and desk lines); here every geometric quad
      // competes on photometric terms. Same shared map, unmasked.
      try {
        val cands = CornerDetect.quadCandidatesFromEdges(edgesFull, dw, dh, 16, 30.0, 0.15)
        for (cand in cands) {
          if (cand.confidence < 0.45) continue
          consider(cand.quad)
        }
      } catch (_: Exception) {
      }
      mark("candC")
      // Candidate D: refit the current winner's sides through nearby
      // mask-boundary points. Hough lines crossing an occluded side
      // follow text or the hand; the boundary in the visible fragments
      // still pins the sheet (or the hand/paper interface).
      try {
        val winner = best?.quad
        if (winner != null) {
          val refit = refitSides(mask, dw, dh, winner)
          if (refit != null) consider(refit)
        }
      } catch (_: Exception) {
      }
      mark("candD")
      if (dbg) {
        println(
          "PAPER-DBG considers=$dbgConsiders " +
            "meansMs=${"%.1f".format(java.util.Locale.US, dbgMeansNs / 1e6)} " +
            "asymMs=${"%.1f".format(java.util.Locale.US, dbgAsymNs / 1e6)}"
        )
      }
      return best
    } catch (_: Exception) {
      return null
    }
  }

  private data class Scaled(val w: Int, val h: Int, val pixels: IntArray)

  private fun downscale(pixels: IntArray, w: Int, h: Int): Scaled {
    val longest = max(w, h)
    if (longest <= DOWNSCALE_LONG_EDGE) return Scaled(w, h, pixels.copyOf(w * h))
    val scale = DOWNSCALE_LONG_EDGE.toDouble() / longest
    val nw = max(1, (w * scale).roundToInt())
    val nh = max(1, (h * scale).roundToInt())
    val out = IntArray(nw * nh)
    for (y in 0 until nh) {
      val sy = ((y / scale).toInt()).coerceIn(0, h - 1)
      for (x in 0 until nw) {
        val sx = ((x / scale).toInt()).coerceIn(0, w - 1)
        out[y * nw + x] = pixels[sy * w + sx]
      }
    }
    return Scaled(nw, nh, out)
  }

  internal fun otsu(luma: IntArray): Double {
    val hist = IntArray(256)
    for (v in luma) hist[v.coerceIn(0, 255)]++
    val total = luma.size.toDouble()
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

  /**
   * Box morphology via two 1D running-sum passes (horizontal then
   * vertical) with zero padding. A box window is exactly separable,
   * so this yields bit-identical results to the naive 2D window at
   * O(r) instead of O(r^2) per pixel -- the r=10 boundary ring drops
   * from 441 to 42 taps per pixel with no output change.
   */
  private fun dilate(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
    if (r <= 0) return mask.copyOf()
    return boxPassV(boxPassH(mask, w, h, r, true), w, h, r, true)
  }

  private fun erode(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
    if (r <= 0) return mask.copyOf()
    return boxPassV(boxPassH(mask, w, h, r, false), w, h, r, false)
  }

  /**
   * One separable 1D pass ([boxPassH] rows, [boxPassV] columns).
   * [dilateMode] ORs the zero-padded window (any set wins) while
   * erosion ANDs it (the full window must be set, out-of-bounds counts
   * as clear -- the same border rule the 2D loops enforced).
   */
  private fun boxPassH(mask: BooleanArray, w: Int, h: Int, r: Int, dilateMode: Boolean): BooleanArray {
    val out = BooleanArray(w * h)
    val need = 2 * r + 1
    for (y in 0 until h) {
      val base = y * w
      var sum = 0
      for (dx in -r..r) {
        val xx = dx
        if (xx in 0 until w && mask[base + xx]) sum++
      }
      for (x in 0 until w) {
        out[base + x] = if (dilateMode) sum > 0 else sum == need
        val add = x + r + 1
        if (add in 0 until w && mask[base + add]) sum++
        val drop = x - r
        if (drop in 0 until w && mask[base + drop]) sum--
      }
    }
    return out
  }

  private fun boxPassV(mask: BooleanArray, w: Int, h: Int, r: Int, dilateMode: Boolean): BooleanArray {
    val out = BooleanArray(w * h)
    val need = 2 * r + 1
    for (x in 0 until w) {
      var sum = 0
      for (dy in -r..r) {
        val yy = dy
        if (yy in 0 until h && mask[yy * w + x]) sum++
      }
      for (y in 0 until h) {
        out[y * w + x] = if (dilateMode) sum > 0 else sum == need
        val add = y + r + 1
        if (add in 0 until h && mask[add * w + x]) sum++
        val drop = y - r
        if (drop in 0 until h && mask[drop * w + x]) sum--
      }
    }
    return out
  }

  private fun close(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray =
    erode(dilate(mask, w, h, r), w, h, r)

  private fun open(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray =
    dilate(erode(mask, w, h, r), w, h, r)

  /**
   * Sobel edge map on luma with the CornerDetect blur/Otsu chain, for
   * support scoring of region quads.
   */
  internal fun sobelEdges(luma: IntArray, w: Int, h: Int): BooleanArray {
    val blurred = CornerDetect.gaussianBlur5(luma, w, h)
    val mag = CornerDetect.sobelMagnitude(blurred, w, h)
    var maxMag = 0.0
    for (v in mag) if (v > maxMag) maxMag = v
    if (!maxMag.isFinite() || maxMag < CornerDetect.MIN_EDGE_STRENGTH) {
      return BooleanArray(w * h)
    }
    return CornerDetect.otsuEdges(mag, w, h, maxMag)
  }

  /**
   * Boundary ring: the +-r band around the mask edge. Restricting Hough
   * to this ring keeps the sheet sides while hiding the text interior
   * and the far background.
   */
  internal fun boundaryRing(mask: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
    val outer = dilate(mask, w, h, r)
    val inner = erode(mask, w, h, r)
    val ring = BooleanArray(w * h) { i -> outer[i] && !inner[i] }
    return ring
  }

  /**
   * Refit each quad side as a total-least-squares line through nearby
   * mask-boundary points (two passes, 20 px gather, 5 px refit). Hough
   * lines crossing an occluded side (a hand over the margin) follow
   * text columns or the hand instead of the sheet edge; the mask
   * boundary in the visible fragments still pins the true line (or the
   * hand/paper interface, which is the sensible visible edge). Sides
   * without enough boundary support keep their Hough line.
   */
  internal fun refitSides(
    mask: BooleanArray,
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>
  ): List<EditMath.NPoint>? {
    if (quad.size != 4) return null
    try {
      // Mask boundary points (4-neighbourhood).
      val bx = mutableListOf<Int>()
      val by = mutableListOf<Int>()
      for (y in 0 until h) {
        for (x in 0 until w) {
          if (!mask[y * w + x]) continue
          if (x > 0 && !mask[y * w + x - 1]) {
            bx.add(x); by.add(y); continue
          }
          if (x < w - 1 && !mask[y * w + x + 1]) {
            bx.add(x); by.add(y); continue
          }
          if (y > 0 && !mask[(y - 1) * w + x]) {
            bx.add(x); by.add(y); continue
          }
          if (y < h - 1 && !mask[(y + 1) * w + x]) {
            bx.add(x); by.add(y)
          }
        }
      }
      if (bx.size < 120) return null
      data class Line(val px: Double, val py: Double, val dx: Double, val dy: Double)
      fun distToSeg(px: Double, py: Double, ax: Double, ay: Double, bxx: Double, byy: Double): Double {
        val vx = bxx - ax
        val vy = byy - ay
        val len2 = vx * vx + vy * vy
        if (!(len2 > 1e-9)) return sqrt((px - ax) * (px - ax) + (py - ay) * (py - ay))
        var t = ((px - ax) * vx + (py - ay) * vy) / len2
        t = t.coerceIn(0.0, 1.0)
        val cx = ax + vx * t
        val cy = ay + vy * t
        return sqrt((px - cx) * (px - cx) + (py - cy) * (py - cy))
      }
      fun fit(pts: List<Pair<Double, Double>>): Line? {
        if (pts.size < 12) return null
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
        // Major axis of the 2x2 covariance.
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
        return Line(mx, my, dx / n, dy / n)
      }
      // RANSAC first fit: the gather around an occluded side holds the
      // true fragments plus junk (hand edge, shelf steps); least squares
      // follows the majority, RANSAC follows the straightest consensus.
      // Deterministic seed: reproducible across runs and tests.
      fun ransacFit(pts: List<Pair<Double, Double>>): Line? {
        if (pts.size < 30) return null
        var seed = 987654321L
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
            if (abs(nx * p.first + ny * p.second - c) <= 4.0) n++
          }
          if (n > bestIn) {
            bestIn = n
            bestA = nx
            bestB = ny
            bestC = c
          }
        }
        if (bestIn < 30) return null
        val inliers = mutableListOf<Pair<Double, Double>>()
        for (p in pts) {
          if (abs(bestA * p.first + bestB * p.second - bestC) <= 4.0) inliers.add(p)
        }
        if (inliers.size < 30) return null
        return fit(inliers)
      }
      val lines = mutableListOf<Line>()
      for (s in 0 until 4) {
        val a = quad[s]
        val b = quad[(s + 1) % 4]
        val ax = a.x * (w - 1)
        val ay = a.y * (h - 1)
        val bxx = b.x * (w - 1)
        val byy = b.y * (h - 1)
        // Wide gather: an occluded side (hand over the margin) sits far
        // from its true line; the visible fragments above and below the
        // occlusion still pin it. The tight second pass drops the junk.
        // Middle-span exclusion: an occlusion (hand) owns the middle of
        // the side and would outvote the clean end fragments in least
        // squares; fitting on the outer thirds keeps both ends anchored.
        val vertical = abs(bxx - ax) < abs(byy - ay)
        val loSpan: Double
        val hiSpan: Double
        if (vertical) {
          loSpan = min(ay, byy)
          hiSpan = max(ay, byy)
        } else {
          loSpan = min(ax, bxx)
          hiSpan = max(ax, bxx)
        }
        val span = hiSpan - loSpan
        fun inMiddle(v: Double): Boolean {
          if (!(span > 1e-9)) return false
          val t = (v - loSpan) / span
          return t > 0.3 && t < 0.7
        }
        var gather = mutableListOf<Pair<Double, Double>>()
        for (i in bx.indices) {
          val x = bx[i].toDouble()
          val y = by[i].toDouble()
          if (distToSeg(x, y, ax, ay, bxx, byy) <= 70.0) {
            if (inMiddle(if (vertical) y else x)) continue
            gather.add(Pair(x, y))
          }
        }
        if (gather.size < 30) return null
        var line = ransacFit(gather) ?: return null
        // Second pass: only points tight to the first fit.
        gather = mutableListOf()
        for (i in bx.indices) {
          val x = bx[i].toDouble()
          val y = by[i].toDouble()
          val cross = abs((x - line.px) * line.dy - (y - line.py) * line.dx)
          if (cross > 10.0) continue
          // Keep the point near the side segment (not its infinite line).
          if (distToSeg(x, y, ax, ay, bxx, byy) > 90.0) continue
          gather.add(Pair(x, y))
        }
        if (gather.size < 30) return null
        line = fit(gather) ?: return null
        lines.add(line)
      }
      // Adjacent-line intersections are the refitted corners.
      fun intersect(l1: Line, l2: Line): Pair<Double, Double>? {
        // Solve l1.p + t*l1.d = l2.p + u*l2.d.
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
      val corners = mutableListOf<EditMath.NPoint>()
      for (s in 0 until 4) {
        // Corner s+1 sits between side s and side s+1; emit TL..BL order
        // via orderCorners below, so collect cyclically here.
        val p = intersect(lines[s], lines[(s + 1) % 4]) ?: return null
        val nx = (p.first / (w - 1)).coerceIn(0.0, 1.0)
        val ny = (p.second / (h - 1)).coerceIn(0.0, 1.0)
        corners.add(EditMath.NPoint(nx, ny))
      }
      return EditMath.orderCorners(corners)
    } catch (_: Exception) {
      return null
    }
  }

  private data class Component(
    val points: IntArray,
    val area: Int,
    val touchesTop: Boolean,
    val touchesBottom: Boolean,
    val touchesLeft: Boolean,
    val touchesRight: Boolean
  )

  private fun largestComponent(mask: BooleanArray, w: Int, h: Int): Component? {
    val n = w * h
    val seen = BooleanArray(n)
    var best: Component? = null
    val stack = IntArray(n)
    val pts = IntArray(n)
    for (s in 0 until n) {
      if (!mask[s] || seen[s]) continue
      var sp = 0
      var pc = 0
      stack[sp++] = s
      seen[s] = true
      var tTop = false
      var tBottom = false
      var tLeft = false
      var tRight = false
      while (sp > 0) {
        val cur = stack[--sp]
        pts[pc++] = cur
        val x = cur % w
        val y = cur / w
        if (y == 0) tTop = true
        if (y == h - 1) tBottom = true
        if (x == 0) tLeft = true
        if (x == w - 1) tRight = true
        // 4-neighbours.
        if (x > 0) {
          val nb = cur - 1
          if (mask[nb] && !seen[nb]) {
            seen[nb] = true
            stack[sp++] = nb
          }
        }
        if (x < w - 1) {
          val nb = cur + 1
          if (mask[nb] && !seen[nb]) {
            seen[nb] = true
            stack[sp++] = nb
          }
        }
        if (y > 0) {
          val nb = cur - w
          if (mask[nb] && !seen[nb]) {
            seen[nb] = true
            stack[sp++] = nb
          }
        }
        if (y < h - 1) {
          val nb = cur + w
          if (mask[nb] && !seen[nb]) {
            seen[nb] = true
            stack[sp++] = nb
          }
        }
      }
      if (best == null || pc > best.area) {
        best = Component(pts.copyOf(pc), pc, tTop, tBottom, tLeft, tRight)
      }
    }
    return best
  }

  private fun convexHull(points: IntArray, w: Int, h: Int): List<Pair<Int, Int>>? {
    // Subsample huge components: the hull only needs the outline.
    val stride = max(1, points.size / 4000)
    val uniq = LinkedHashSet<Long>()
    var i = 0
    while (i < points.size) {
      val p = points[i]
      uniq.add(p.toLong())
      i += stride
    }
    if (uniq.size < 4) return null
    val sorted = uniq.map { p -> Pair((p % w).toInt(), (p / w).toInt()) }
      .sortedWith(compareBy({ it.first }, { it.second }))
    fun cross(o: Pair<Int, Int>, a: Pair<Int, Int>, b: Pair<Int, Int>): Long {
      return (a.first - o.first).toLong() * (b.second - o.second) -
        (a.second - o.second).toLong() * (b.first - o.first)
    }
    val lower = mutableListOf<Pair<Int, Int>>()
    for (p in sorted) {
      while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0) {
        lower.removeAt(lower.size - 1)
      }
      lower.add(p)
    }
    val upper = mutableListOf<Pair<Int, Int>>()
    for (p in sorted.reversed()) {
      while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0) {
        upper.removeAt(upper.size - 1)
      }
      upper.add(p)
    }
    // Concatenate without duplicate endpoints.
    lower.removeAt(lower.size - 1)
    upper.removeAt(upper.size - 1)
    val hull = lower + upper
    if (hull.size < 4) return null
    return hull
  }

  /**
   * Hull extremes along the two diagonals: min/max of (x+y) and (x-y).
   * For a convex sheet these are its four corners; a hand notch on an
   * edge cannot move them unless it eats a corner outright.
   */
  internal fun quadFromHull(hull: List<Pair<Int, Int>>): List<Pair<Int, Int>>? {
    if (hull.size < 4) return null
    var minSum = hull[0]
    var maxSum = hull[0]
    var minDiff = hull[0]
    var maxDiff = hull[0]
    var minSumV = Int.MAX_VALUE
    var maxSumV = Int.MIN_VALUE
    var minDiffV = Int.MAX_VALUE
    var maxDiffV = Int.MIN_VALUE
    for (p in hull) {
      val s = p.first + p.second
      val d = p.first - p.second
      if (s < minSumV) {
        minSumV = s
        minSum = p
      }
      if (s > maxSumV) {
        maxSumV = s
        maxSum = p
      }
      if (d < minDiffV) {
        minDiffV = d
        minDiff = p
      }
      if (d > maxDiffV) {
        maxDiffV = d
        maxDiff = p
      }
    }
    val distinct = linkedSetOf(minSum, maxSum, minDiff, maxDiff)
    if (distinct.size != 4) return null
    return distinct.toList()
  }

  private fun insideOutsideMeans(
    luma: IntArray,
    w: Int,
    h: Int,
    quad: List<EditMath.NPoint>
  ): Pair<Double, Double> {
    var sumIn = 0L
    var nIn = 0L
    var sumOut = 0L
    var nOut = 0L
    // Hoisted side coefficients: the same subtractions and products
    // `pointInQuad` evaluates per pixel, computed once (identical
    // doubles, identical order per side). The bounding box (with the
    // same 1e-9 slack) rejects background pixels with four compares:
    // a pixel strictly outside the box is strictly outside the quad.
    val dx = DoubleArray(4)
    val dy = DoubleArray(4)
    val ox = DoubleArray(4)
    val oy = DoubleArray(4)
    var minX = Double.POSITIVE_INFINITY
    var maxX = Double.NEGATIVE_INFINITY
    var minY = Double.POSITIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      dx[i] = b.x - a.x
      dy[i] = b.y - a.y
      ox[i] = a.x
      oy[i] = a.y
      if (a.x < minX) minX = a.x
      if (a.x > maxX) maxX = a.x
      if (a.y < minY) minY = a.y
      if (a.y > maxY) maxY = a.y
    }
    val eps = 1e-9
    // Stride keeps the scan cheap on the downscale; the gap is large.
    val stride = 2
    val wDen = (w - 1).toDouble()
    val hDen = (h - 1).toDouble()
    var y = 0
    while (y < h) {
      val ny = y.toDouble() / hDen
      val rowOut = ny < minY - eps || ny > maxY + eps
      val base = y * w
      var x = 0
      while (x < w) {
        val nx = x.toDouble() / wDen
        var inside: Boolean
        if (rowOut || nx < minX - eps || nx > maxX + eps) {
          inside = false
        } else {
          var sign = 0
          var i = 0
          while (true) {
            val cross = dx[i] * (ny - oy[i]) - dy[i] * (nx - ox[i])
            val s = when {
              cross > 1e-9 -> 1
              cross < -1e-9 -> -1
              else -> 0
            }
            if (s != 0) {
              if (sign == 0) sign = s
              else if (sign != s) break
            }
            i++
            if (i == 4) break
          }
          inside = i == 4
        }
        if (inside) {
          sumIn += luma[base + x]
          nIn++
        } else {
          sumOut += luma[base + x]
          nOut++
        }
        x += stride
      }
      y += stride
    }
    if (nIn == 0L || nOut == 0L) return Pair(0.0, 255.0)
    return Pair(sumIn.toDouble() / nIn, sumOut.toDouble() / nOut)
  }

  private fun pointInQuad(nx: Double, ny: Double, quad: List<EditMath.NPoint>): Boolean {
    var sign = 0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      val cross = (b.x - a.x) * (ny - a.y) - (b.y - a.y) * (nx - a.x)
      val s = when {
        cross > 1e-9 -> 1
        cross < -1e-9 -> -1
        else -> 0
      }
      if (s != 0) {
        if (sign == 0) sign = s
        else if (sign != s) return false
      }
    }
    return true
  }
}
