package app.tauri.capture.ml

import kotlin.math.roundToInt

/**
 * T30-B S5/S6/S8: automatic page flattening (frozen research variant A7).
 *
 * Exact Kotlin port of `scripts/t30/final2_run.py` (+ the helpers it
 * imports from `scripts/t30/margin2_run.py` / `margin2_fix.py`):
 *
 * - L71 accepted variant (blind user judgment over 249 photos:
 *   flattened better in 226, equal in 22, worse in 1, zero content
 *   loss): tight upright page warp + 10 % paper-colour margin per side
 *   (`margin2_fix.build_padded`, the `v2_paper10` path) -> UVDoc grid
 *   model -> mask M in output space (each output pixel whose source
 *   lies inside the ORIGINAL unexpanded quad) -> axis-aligned crop
 *   with the rectangle rule tau = 0.90 (outermost line with coverage
 *   >= tau, `final2_run.axis_crop`). No remap back to the original
 *   outline (L70 lesson: following the curved outline undoes the
 *   flattening).
 * - S8 full resolution: the dewarp applies at the photo's working
 *   resolution by upsampling the 45x31 grid (bilinear) instead of the
 *   model's capped size, as T30 originally required; memory is capped
 *   ([WORKING_MAX_PIXELS]).
 *
 * Pure Kotlin on `IntArray`/`DoubleArray` (no Android imports) so every
 * step stays JVM-testable against the golden values produced by
 * `scripts/t30/a7_parity.py` (synthetic page, no user photos). The
 * ONNX call itself is injected ([GridInfer]), so the orchestration
 * ([flattenPage]) is testable with fake grids; never throws (any
 * failure, including a degenerate/no-box crop, yields null and the
 * caller keeps the non-flattened result, S6).
 */
object PageDewarpA7 {

  /** T30-A7 margin: 10 % of the page side per side (`M = 0.10`). */
  const val MARGIN_FRAC = 0.10

  /** T30-A7 rectangle rule (`TAUS = (0.90, 0.97)`, judged tau = 0.90). */
  const val TAU = 0.90

  /** Grid model output resolution (`p2o.pd_op.add.41.0` is [1,2,45,31]). */
  const val GRID_GH = 45
  const val GRID_GW = 31

  /**
   * Working-resolution memory cap (px): the padded page is downscaled
   * to fit before the float remap (fmap 8 B/px + source + output).
   * A 2048-px-long-side page stays full resolution; a 12 MP warp is
   * scaled (~8 MP peak ~130 MB transient, freed on return).
   */
  const val WORKING_MAX_PIXELS = 8_000_000L

  /** Paper-colour estimate scale (`paper_color` warps at <= 400 px). */
  const val PAPER_ESTIMATE_LONG_EDGE = 400

  /** Degenerate-crop guard: a qualifying box must span this many px. */
  const val MIN_BOX_SIDE = 16

  /**
   * Degenerate-crop guard: a qualifying box must cover this fraction
   * of the dewarped frame. A failed inference yields a sliver or an
   * empty mask; S6 keeps the original instead of writing it.
   */
  const val MIN_BOX_FRAC = 0.25

  /** One sampling grid inference (injected; the model call in production). */
  fun interface GridInfer {
    /** Returns the normalized grid (gh*gw*2, x fastest) or null. */
    fun infer(argb: IntArray, w: Int, h: Int): GridSample?
  }

  /** Normalized backward grid in output space (channels x, y). */
  data class GridSample(
    val grid: DoubleArray,
    val gw: Int,
    val gh: Int,
    val inferMs: Long
  )

  /** Flattened page crop (pixels into the dewarped frame, exclusive). */
  data class Flattened(
    val pixels: IntArray,
    val w: Int,
    val h: Int,
    val box: IntArray,
    val maskFrac: Double,
    val paperBgr: IntArray,
    val inferMs: Long,
    val totalMs: Long
  )

  /** Expanded quad + its diagonal and push (`expand_noclamp` info). */
  data class ExpandedQuad(
    /** Corners TL, TR, BR, BL as x0, y0, .. x3, y3 (may leave the frame). */
    val points: DoubleArray,
    val diag: Double,
    val pushPx: Double
  )

  /**
   * Ports `margin2_run.expand_noclamp`: pushes each corner outward from
   * the centroid by `m * diag` (mean of the two diagonals). No clamping:
   * the caller fills out-of-image parts with the paper colour.
   */
  fun expandQuadNoClamp(corners: DoubleArray, m: Double = MARGIN_FRAC): ExpandedQuad {
    require(corners.size == 8) { "need 4 corners" }
    val cx = (corners[0] + corners[2] + corners[4] + corners[6]) / 4.0
    val cy = (corners[1] + corners[3] + corners[5] + corners[7]) / 4.0
    fun dist(ax: Double, ay: Double, bx: Double, by: Double): Double {
      val dx = ax - bx
      val dy = ay - by
      return kotlin.math.sqrt(dx * dx + dy * dy)
    }
    val diag = (dist(corners[0], corners[1], corners[4], corners[5]) +
      dist(corners[2], corners[3], corners[6], corners[7])) / 2.0
    val out = DoubleArray(8)
    for (i in 0 until 4) {
      val px = corners[i * 2]
      val py = corners[i * 2 + 1]
      val vx = px - cx
      val vy = py - cy
      val n = kotlin.math.sqrt(vx * vx + vy * vy)
      out[i * 2] = px + (vx / (n + 1e-9)) * m * diag
      out[i * 2 + 1] = py + (vy / (n + 1e-9)) * m * diag
    }
    return ExpandedQuad(out, diag, m * diag)
  }

  /**
   * Ports `margin2_run.paper_color`: median BGR of the outer 3 px ring
   * (matches `np.median` + `int()`: even counts average the two middle
   * values, truncation toward zero). The caller passes the <= 400 px
   * estimate warp; this function just reads the ring.
   */
  fun paperColorRing(argb: IntArray, w: Int, h: Int): IntArray {
    require(w > 0 && h > 0 && argb.size >= w * h) { "bad image $w x $h" }
    val bs = ArrayList<Int>(4096)
    val gs = ArrayList<Int>(4096)
    val rs = ArrayList<Int>(4096)
    for (y in 0 until h) {
      for (x in 0 until w) {
        if (y >= 3 && y < h - 3 && x >= 3 && x < w - 3) continue
        val px = argb[y * w + x]
        bs.add(px and 0xFF)
        gs.add((px shr 8) and 0xFF)
        rs.add((px shr 16) and 0xFF)
      }
    }
    if (bs.isEmpty()) return intArrayOf(255, 255, 255)
    fun median(v: ArrayList<Int>): Int {
      v.sort()
      val n = v.size
      return if (n % 2 == 1) v[n / 2] else ((v[n / 2 - 1] + v[n / 2]) / 2)
    }
    return intArrayOf(median(bs), median(gs), median(rs))
  }

  /**
   * Ports `final2_run.output_mask`: bool mask (h*w) of output pixels
   * whose normalized source lies inside the ORIGINAL unexpanded quad
   * [rect] (x0, y0, x1, y1 in padded px, inclusive like the reference
   * `inside_convex_quad`). [fmap] is (h*w*2), x fastest, channels x, y.
   */
  fun outputMask(
    fmap: DoubleArray,
    w: Int,
    h: Int,
    rect: DoubleArray
  ): BooleanArray {
    require(w > 0 && h > 0 && fmap.size == w * h * 2) { "bad fmap $w x $h" }
    require(rect.size == 4) { "need rect" }
    val (x0, y0, x1, y1) = rect
    val out = BooleanArray(w * h)
    for (i in 0 until w * h) {
      val sx = (fmap[i * 2] + 1.0) / 2.0 * w - 0.5
      val sy = (fmap[i * 2 + 1] + 1.0) / 2.0 * h - 0.5
      out[i] = sx >= x0 && sx <= x1 && sy >= y0 && sy <= y1
    }
    return out
  }

  /**
   * Ports `final2_run.axis_crop`: each side sits at the OUTERMOST
   * row/column whose along-line mask coverage reaches [tau]. Returns
   * (x0, y0, x1, y1) exclusive, or null when no line qualifies (the
   * caller skips the flatten, S6).
   */
  fun axisCrop(mask: BooleanArray, w: Int, h: Int, tau: Double = TAU): IntArray? {
    require(w > 0 && h > 0 && mask.size == w * h) { "bad mask $w x $h" }
    var yTop = -1
    var yBot = -1
    for (y in 0 until h) {
      var n = 0
      for (x in 0 until w) if (mask[y * w + x]) n++
      if (n.toDouble() / w >= tau) {
        if (yTop < 0) yTop = y
        yBot = y
      }
    }
    var xLeft = -1
    var xRight = -1
    for (x in 0 until w) {
      var n = 0
      for (y in 0 until h) if (mask[y * w + x]) n++
      if (n.toDouble() / h >= tau) {
        if (xLeft < 0) xLeft = x
        xRight = x
      }
    }
    if (yTop < 0 || xLeft < 0) return null
    return intArrayOf(xLeft, yTop, xRight + 1, yBot + 1)
  }

  /**
   * Degenerate-crop guard (no counterpart in the research script: a
   * failed inference can still qualify a sliver). True when the box
   * spans enough of the frame to be a page; else the caller skips.
   */
  fun validCropBox(box: IntArray, w: Int, h: Int): Boolean {
    if (box.size != 4) return false
    val bw = box[2] - box[0]
    val bh = box[3] - box[1]
    if (bw < MIN_BOX_SIDE || bh < MIN_BOX_SIDE) return false
    if (box[0] < 0 || box[1] < 0 || box[2] > w || box[3] > h) return false
    return (bw.toLong() * bh.toDouble()) / (w.toLong() * h) >= MIN_BOX_FRAC
  }

  /**
   * Bilinear grid upsample (gh*gw*2 -> h*w*2) with half-pixel centers
   * (verified bit-close to `cv2.resize(INTER_LINEAR)` in
   * `scripts/t30/a7_parity.py`: max diff 4.8e-08 on float32).
   */
  fun upsampleGridBilinear(
    grid: DoubleArray,
    gw: Int,
    gh: Int,
    w: Int,
    h: Int
  ): DoubleArray {
    require(gw > 0 && gh > 0 && w > 0 && h > 0 && grid.size == gw * gh * 2) {
      "bad grid $gw x $gh -> $w x $h"
    }
    val out = DoubleArray(w * h * 2)
    for (y in 0 until h) {
      var fy = (y + 0.5) * gh / h - 0.5
      fy = fy.coerceIn(0.0, (gh - 1).toDouble())
      val y0 = fy.toInt().coerceIn(0, gh - 1)
      val y1 = (y0 + 1).coerceIn(0, gh - 1)
      val wy = fy - y0
      for (x in 0 until w) {
        var fx = (x + 0.5) * gw / w - 0.5
        fx = fx.coerceIn(0.0, (gw - 1).toDouble())
        val x0 = fx.toInt().coerceIn(0, gw - 1)
        val x1 = (x0 + 1).coerceIn(0, gw - 1)
        val wx = fx - x0
        for (c in 0 until 2) {
          val v00 = grid[(y0 * gw + x0) * 2 + c]
          val v10 = grid[(y0 * gw + x1) * 2 + c]
          val v01 = grid[(y1 * gw + x0) * 2 + c]
          val v11 = grid[(y1 * gw + x1) * 2 + c]
          out[(y * w + x) * 2 + c] =
            v00 * (1 - wy) * (1 - wx) + v10 * (1 - wy) * wx +
            v01 * wy * (1 - wx) + v11 * wy * wx
        }
      }
    }
    return out
  }

  /** Normalized grid -> pixel source coords (`output_mask` forward map). */
  fun gridToPixels(fmap: DoubleArray, w: Int, h: Int): DoubleArray {
    require(w > 0 && h > 0 && fmap.size == w * h * 2) { "bad fmap" }
    val out = DoubleArray(w * h * 2)
    for (i in 0 until w * h) {
      out[i * 2] = (fmap[i * 2] + 1.0) / 2.0 * w - 0.5
      out[i * 2 + 1] = (fmap[i * 2 + 1] + 1.0) / 2.0 * h - 0.5
    }
    return out
  }

  /**
   * Bilinear remap with replicate border (the full-resolution dewarp:
   * resamples [src] at [mapPx] source coords). Matches OpenCV
   * `BORDER_REPLICATE` sampling; out-of-page taps read the paper pad.
   */
  fun remapBilinear(src: IntArray, w: Int, h: Int, mapPx: DoubleArray): IntArray {
    require(w > 0 && h > 0 && src.size >= w * h && mapPx.size == w * h * 2) {
      "bad remap $w x $h"
    }
    val out = IntArray(w * h)
    for (i in 0 until w * h) {
      val fx = mapPx[i * 2].coerceIn(0.0, (w - 1).toDouble())
      val fy = mapPx[i * 2 + 1].coerceIn(0.0, (h - 1).toDouble())
      val x0 = fx.toInt().coerceIn(0, w - 1)
      val y0 = fy.toInt().coerceIn(0, h - 1)
      val x1 = (x0 + 1).coerceIn(0, w - 1)
      val y1 = (y0 + 1).coerceIn(0, h - 1)
      val wx = fx - x0
      val wy = fy - y0
      val p00 = src[y0 * w + x0]
      val p10 = src[y0 * w + x1]
      val p01 = src[y1 * w + x0]
      val p11 = src[y1 * w + x1]
      fun chan(shift: Int): Int {
        val v = ((p00 shr shift) and 0xFF) * (1 - wx) * (1 - wy) +
          ((p10 shr shift) and 0xFF) * wx * (1 - wy) +
          ((p01 shr shift) and 0xFF) * (1 - wx) * wy +
          ((p11 shr shift) and 0xFF) * wx * wy
        return v.roundToInt().coerceIn(0, 255)
      }
      out[i] = (0xFF shl 24) or (chan(16) shl 16) or (chan(8) shl 8) or chan(0)
    }
    return out
  }

  /**
   * Working size under the memory cap (never upscales, never below
   * 1 px; keeps the aspect). The model input cap lives in
   * `UvDocDewarper` ([UvDocDewarper.MAX_SIDE]); this one bounds the
   * float remap working copy.
   */
  fun workingSize(w: Int, h: Int, maxPixels: Long = WORKING_MAX_PIXELS): Pair<Int, Int> {
    if (w <= 0 || h <= 0) return Pair(0, 0)
    val pixels = w.toLong() * h
    if (pixels <= maxPixels) return Pair(w, h)
    val scale = kotlin.math.sqrt(maxPixels.toDouble() / pixels)
    return Pair(
      (w * scale).roundToInt().coerceAtLeast(1),
      (h * scale).roundToInt().coerceAtLeast(1)
    )
  }

  /**
   * Full A7 orchestration on one upright page warp ([argb]/[w]/[h],
   * the corrected page like `margin2_fix.build_padded`'s `up0`):
   * 10 % paper pad -> grid inference at the capped size -> bilinear
   * grid upsample to the working resolution -> full-res remap -> mask
   * -> tau crop. Returns null on any failure or degenerate crop (the
   * caller keeps the non-flattened result, S6). Never throws.
   */
  fun flattenPage(
    argb: IntArray,
    w: Int,
    h: Int,
    infer: GridInfer
  ): Flattened? {
    return try {
      flattenPageOrThrow(argb, w, h, infer)
    } catch (_: Throwable) {
      null
    }
  }

  private fun flattenPageOrThrow(
    argb: IntArray,
    w: Int,
    h: Int,
    infer: GridInfer
  ): Flattened? {
    if (w <= 0 || h <= 0 || argb.size < w * h) return null
    val t0 = System.nanoTime()
    // Working copy under the memory cap (usually the input itself).
    val (ww, hh) = workingSize(w, h)
    if (ww <= 0 || hh <= 0) return null
    val work = if (ww == w && hh == h) argb.copyOf(w * h)
    else UvDocDewarper.downscaleBilinear(argb, w, h, ww, hh)
    val w0 = ww
    val h0 = hh
    // Paper colour from the <= 400 px estimate (like `paper_color`).
    val estScale = PAPER_ESTIMATE_LONG_EDGE.toDouble() / maxOf(w0, h0)
    val est = if (estScale >= 1.0) work
    else UvDocDewarper.downscaleBilinear(
      work, w0, h0,
      maxOf(1, (w0 * estScale).roundToInt()),
      maxOf(1, (h0 * estScale).roundToInt())
    )
    val ew = if (est === work) w0 else maxOf(1, (w0 * estScale).roundToInt())
    val eh = if (est === work) h0 else maxOf(1, (h0 * estScale).roundToInt())
    val paper = paperColorRing(est, ew, eh)
    // v2_paper10 pad: 10 % per side, constant paper fill.
    val px = (MARGIN_FRAC * w0).roundToInt()
    val py = (MARGIN_FRAC * h0).roundToInt()
    val padArgb = (0xFF shl 24) or (paper[2] shl 16) or (paper[1] shl 8) or paper[0]
    val paddedW = w0 + 2 * px
    val paddedH = h0 + 2 * py
    if (paddedW <= 0 || paddedH <= 0) return null
    val padded = IntArray(paddedW * paddedH) { padArgb }
    for (y in 0 until h0) {
      System.arraycopy(work, y * w0, padded, (y + py) * paddedW + px, w0)
    }
    // Grid inference at the capped size (the grid is resolution-free).
    val (cw, ch) = UvDocDewarper.cappedSize(paddedW, paddedH)
    if (cw <= 0 || ch <= 0) return null
    val modelIn = if (cw == paddedW && ch == paddedH) padded
    else UvDocDewarper.downscaleBilinear(padded, paddedW, paddedH, cw, ch)
    val sample = infer.infer(modelIn, cw, ch) ?: return null
    if (sample.gw < 8 || sample.gh < 8) return null
    if (sample.grid.size != sample.gw * sample.gh * 2) return null
    // Full resolution: upsample the grid, remap the padded page.
    val fmapFull = upsampleGridBilinear(sample.grid, sample.gw, sample.gh, paddedW, paddedH)
    val mapPx = gridToPixels(fmapFull, paddedW, paddedH)
    val dew = remapBilinear(padded, paddedW, paddedH, mapPx)
    // Mask in output space (source inside the ORIGINAL unexpanded quad,
    // the central rect) + the tau rectangle rule. No remap back (L70).
    val rect = doubleArrayOf(
      px.toDouble(), py.toDouble(),
      (px + w0).toDouble(), (py + h0).toDouble()
    )
    val mask = outputMask(fmapFull, paddedW, paddedH, rect)
    var inside = 0
    for (v in mask) if (v) inside++
    val maskFrac = inside.toDouble() / mask.size
    val box = axisCrop(mask, paddedW, paddedH, TAU) ?: return null
    if (!validCropBox(box, paddedW, paddedH)) return null
    val bw = box[2] - box[0]
    val bh = box[3] - box[1]
    val out = IntArray(bw * bh)
    for (y in 0 until bh) {
      System.arraycopy(dew, (box[1] + y) * paddedW + box[0], out, y * bw, bw)
    }
    val totalMs = (System.nanoTime() - t0) / 1_000_000
    return Flattened(out, bw, bh, box, maskFrac, paper, sample.inferMs, totalMs)
  }
}
