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
 *   resolution by upsampling the 45x31 grid (bilinear, `align_corners`
 *   exactly like the pinned graph's own `Resize.1`, JD-A-005) instead
 *   of the model's capped size, as T30 originally required. The remap
 *   samples with the graph's `GridSample` convention (`align_corners=1`);
 *   the mask keeps `final2_run.output_mask`'s formula (what L71 judged).
 * - Memory (JD-A-007/JD-B-001): the cap budgets the PADDED frame
 *   ([WORKING_MAX_PIXELS]) and the dense grid is never materialized:
 *   the mask counts and the crop remap stream one interpolated grid row
 *   at a time, and only the crop box is remapped. See [peakHeapBytes].
 * - Degenerate grids (JD-A-010): besides the output-box checks, the
 *   crop must sample a real share of the ORIGINAL page
 *   ([MIN_SOURCE_COVERAGE]); a grid collapsed to a point or a strip
 *   is skipped and the readable page is kept.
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
   * Working-resolution memory cap (px) of the PADDED frame (page + 10 %
   * pad per side = 1.44x the page). The page is decoded/downscaled so
   * the padded frame fits ([sourceWorkingSize]): ~4.17 MP of page, e.g.
   * 2357x1767 for 4:3, so a 2048-px-long-side page stays full
   * resolution. Java-heap peak at the cap ~72 MB ([peakHeapBytes]:
   * input 4 B/px + padded 4 B/px + crop 4 B/px, or the model input
   * during inference), well under a 256 MiB heap.
   */
  const val WORKING_MAX_PIXELS = 6_000_000L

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

  /**
   * JD-A-010 degenerate-grid guard: share of the ORIGINAL page (the
   * unexpanded central rect, split into [COVERAGE_CELLS]^2 cells) that
   * the crop box must actually sample. A real flatten samples ~all of
   * it; a grid collapsed to a point/strip samples almost none.
   */
  const val MIN_SOURCE_COVERAGE = 0.5

  /** Cells per axis of the source-coverage occupancy grid. */
  const val COVERAGE_CELLS = 32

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
      val sx = maskCoord(fmap[i * 2], w)
      val sy = maskCoord(fmap[i * 2 + 1], h)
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
    val rowCnt = IntArray(h)
    val colCnt = IntArray(w)
    for (y in 0 until h) {
      for (x in 0 until w) {
        if (mask[y * w + x]) {
          rowCnt[y]++
          colCnt[x]++
        }
      }
    }
    return axisCropFromCounts(rowCnt, colCnt, w, h, tau)
  }

  /** [axisCrop] from per-row/per-column mask counts (streaming path). */
  private fun axisCropFromCounts(rowCnt: IntArray, colCnt: IntArray, w: Int, h: Int, tau: Double): IntArray? {
    var yTop = -1
    var yBot = -1
    for (y in 0 until h) {
      if (rowCnt[y].toDouble() / w >= tau) {
        if (yTop < 0) yTop = y
        yBot = y
      }
    }
    var xLeft = -1
    var xRight = -1
    for (x in 0 until w) {
      if (colCnt[x].toDouble() / h >= tau) {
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
   * JD-A-005: bilinear grid upsample (gh*gw*2 -> h*w*2) with
   * `align_corners` (`x_src = x * (gw - 1) / (w - 1)`), the mapping of
   * the pinned e09d22de graph's `Resize.1` that produces the dense map
   * `final2_run.py` reads (golden: ORT Resize node in
   * `scripts/t30/a7_parity.py`; model parity in `UvDocGridParityTest`).
   * Dense helper for tests/reference; [flattenPage] streams rows.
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
    val field = GridField(grid, gw, gh, w, h)
    val out = DoubleArray(w * h * 2)
    val row = DoubleArray(w * 2)
    for (y in 0 until h) {
      field.rowInto(y, row)
      System.arraycopy(row, 0, out, y * w * 2, w * 2)
    }
    return out
  }

  /**
   * One align-corners interpolated grid row at a time (x fastest,
   * channels x, y): per-column/per-row taps are precomputed, so the
   * dense h*w*2 map never exists (JD-B-001). Bit-identical to
   * [upsampleGridBilinear], which is built on it.
   */
  private class GridField(
    private val grid: DoubleArray,
    private val gw: Int,
    gh: Int,
    private val w: Int,
    h: Int
  ) {
    private val xi0 = IntArray(w)
    private val xi1 = IntArray(w)
    private val xw = DoubleArray(w)
    private val yi0 = IntArray(h)
    private val yi1 = IntArray(h)
    private val yw = DoubleArray(h)

    init {
      for (x in 0 until w) {
        val fx = alignCorners(x, w, gw)
        xi0[x] = fx.toInt().coerceIn(0, gw - 1)
        xi1[x] = (xi0[x] + 1).coerceIn(0, gw - 1)
        xw[x] = fx - xi0[x]
      }
      for (y in 0 until h) {
        val fy = alignCorners(y, h, gh)
        yi0[y] = fy.toInt().coerceIn(0, gh - 1)
        yi1[y] = (yi0[y] + 1).coerceIn(0, gh - 1)
        yw[y] = fy - yi0[y]
      }
    }

    fun rowInto(y: Int, out: DoubleArray) {
      val y0 = yi0[y]
      val y1 = yi1[y]
      val wy = yw[y]
      for (x in 0 until w) {
        val x0 = xi0[x]
        val x1 = xi1[x]
        val wx = xw[x]
        for (c in 0 until 2) {
          val v00 = grid[(y0 * gw + x0) * 2 + c]
          val v10 = grid[(y0 * gw + x1) * 2 + c]
          val v01 = grid[(y1 * gw + x0) * 2 + c]
          val v11 = grid[(y1 * gw + x1) * 2 + c]
          out[x * 2 + c] =
            v00 * (1 - wy) * (1 - wx) + v10 * (1 - wy) * wx +
            v01 * wy * (1 - wx) + v11 * wy * wx
        }
      }
    }

    private fun alignCorners(i: Int, n: Int, g: Int): Double {
      if (n <= 1 || g <= 1) return 0.0
      return (i.toDouble() * (g - 1) / (n - 1)).coerceIn(0.0, (g - 1).toDouble())
    }
  }

  /** `GridSample(align_corners=1)` normalized -> pixel coordinate. */
  private fun sampleCoord(g: Double, n: Int): Double = (g + 1.0) / 2.0 * (n - 1)

  /** `final2_run.output_mask` normalized -> pixel coordinate (judged mask). */
  private fun maskCoord(g: Double, n: Int): Double = (g + 1.0) / 2.0 * n - 0.5

  /**
   * Normalized grid -> pixel source coords with the graph's
   * `GridSample(align_corners=1)` convention (JD-A-005): -1 / +1 are
   * the first / last pixel centers.
   */
  fun gridToPixels(fmap: DoubleArray, w: Int, h: Int): DoubleArray {
    require(w > 0 && h > 0 && fmap.size == w * h * 2) { "bad fmap" }
    val out = DoubleArray(w * h * 2)
    for (i in 0 until w * h) {
      out[i * 2] = sampleCoord(fmap[i * 2], w)
      out[i * 2 + 1] = sampleCoord(fmap[i * 2 + 1], h)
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
    for (i in 0 until w * h) out[i] = sampleBilinear(src, w, h, mapPx[i * 2], mapPx[i * 2 + 1])
    return out
  }

  /** One replicate-border bilinear tap (shared by [remapBilinear] and the crop remap). */
  private fun sampleBilinear(src: IntArray, w: Int, h: Int, sx: Double, sy: Double): Int {
    val fx = sx.coerceIn(0.0, (w - 1).toDouble())
    val fy = sy.coerceIn(0.0, (h - 1).toDouble())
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
    return (0xFF shl 24) or (chan(16) shl 16) or (chan(8) shl 8) or chan(0)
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

  /** Padded frame of a [w]x[h] page (`v2_paper10`: 10 % per side, rounded). */
  fun paddedSize(w: Int, h: Int): Pair<Int, Int> =
    Pair(w + 2 * (MARGIN_FRAC * w).roundToInt(), h + 2 * (MARGIN_FRAC * h).roundToInt())

  /**
   * JD-A-007/JD-B-001: page working size whose PADDED frame fits
   * [maxPaddedPixels] (never upscales, keeps the aspect). The decoder
   * uses it too, so the page array handed to [flattenPage] is already
   * bounded.
   */
  fun sourceWorkingSize(w: Int, h: Int, maxPaddedPixels: Long = WORKING_MAX_PIXELS): Pair<Int, Int> {
    if (w <= 0 || h <= 0) return Pair(0, 0)
    fun fits(a: Int, b: Int): Boolean {
      val (pw, ph) = paddedSize(a, b)
      return pw.toLong() * ph <= maxPaddedPixels
    }
    if (fits(w, h)) return Pair(w, h)
    var scale = kotlin.math.sqrt(maxPaddedPixels.toDouble() / (w.toLong() * h * (1 + 2 * MARGIN_FRAC) * (1 + 2 * MARGIN_FRAC)))
    while (true) {
      val tw = maxOf(1, (w * scale).toInt())
      val th = maxOf(1, (h * scale).toInt())
      if (fits(tw, th) || (tw == 1 && th == 1)) return Pair(tw, th)
      scale *= 0.995
    }
  }

  /**
   * JD-A-007/JD-B-001 Java-heap allocation budget (bytes) of
   * [flattenPage] on a [w]x[h] input array (bitmaps and ORT tensors
   * live in native memory and are not counted). Peak of the stages:
   * - pad: input (4 B/px) + downscaled working copy (4 B/px, only when
   *   the caller did not decode at [sourceWorkingSize]) + padded frame
   *   (4 B/padded px) + the <= 400 px paper estimate;
   * - infer: input + padded + capped model input ARGB (4 B/px, absent
   *   when the padded frame is under the cap) + float CHW (12 B/px);
   * - crop: input + padded + crop output (<= 4 B/padded px) + the
   *   per-row/column grid taps, the row buffer, counts and occupancy.
   * No dense grid/map exists (the former two DoubleArray(w*h*2) were
   * 32 B/padded px).
   */
  fun peakHeapBytes(w: Int, h: Int, maxPaddedPixels: Long = WORKING_MAX_PIXELS): Long {
    if (w <= 0 || h <= 0) return 0L
    val input = 4L * w * h
    val (ww, hh) = sourceWorkingSize(w, h, maxPaddedPixels)
    val work = if (ww == w && hh == h) 0L else 4L * ww * hh
    val (pw, ph) = paddedSize(ww, hh)
    val padded = 4L * pw * ph
    val estScale = minOf(1.0, PAPER_ESTIMATE_LONG_EDGE.toDouble() / maxOf(ww, hh))
    val est = if (estScale >= 1.0) 0L
    else 4L * maxOf(1, (ww * estScale).roundToInt()) * maxOf(1, (hh * estScale).roundToInt())
    val (cw, ch) = UvDocDewarper.cappedSize(pw, ph)
    val nc = cw.toLong() * ch
    val modelIn = if (cw == pw && ch == ph) 0L else 4L * nc
    val floatIn = 12L * nc
    val gridBytes = GRID_GW.toLong() * GRID_GH * 2 * 8 * 2
    val side = 16L * (pw + ph) + 16L * pw + 4L * (pw + ph) + COVERAGE_CELLS.toLong() * COVERAGE_CELLS
    val pad = input + work + padded + est
    val infer = input + padded + modelIn + floatIn + gridBytes
    val crop = input + padded + padded + side + gridBytes
    return maxOf(pad, maxOf(infer, crop))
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
    infer: GridInfer,
    maxPaddedPixels: Long = WORKING_MAX_PIXELS
  ): Flattened? {
    return try {
      flattenPageOrThrow(argb, w, h, infer, maxPaddedPixels)
    } catch (_: Throwable) {
      null
    }
  }

  private fun flattenPageOrThrow(
    argb: IntArray,
    w: Int,
    h: Int,
    infer: GridInfer,
    maxPaddedPixels: Long
  ): Flattened? {
    if (w <= 0 || h <= 0 || argb.size < w * h) return null
    val t0 = System.nanoTime()
    // Working page under the PADDED cap (usually the input itself: the
    // decoder already bounds it; no defensive copy, the input is read-only).
    val (w0, h0) = sourceWorkingSize(w, h, maxPaddedPixels)
    if (w0 <= 0 || h0 <= 0) return null
    var work: IntArray? = if (w0 == w && h0 == h) argb
    else UvDocDewarper.downscaleBilinear(argb, w, h, w0, h0)
    val page = work!!
    // Paper colour from the <= 400 px estimate (like `paper_color`).
    val estScale = PAPER_ESTIMATE_LONG_EDGE.toDouble() / maxOf(w0, h0)
    val paper = if (estScale >= 1.0) {
      paperColorRing(page, w0, h0)
    } else {
      val ew = maxOf(1, (w0 * estScale).roundToInt())
      val eh = maxOf(1, (h0 * estScale).roundToInt())
      paperColorRing(UvDocDewarper.downscaleBilinear(page, w0, h0, ew, eh), ew, eh)
    }
    // v2_paper10 pad: 10 % per side, constant paper fill.
    val px = (MARGIN_FRAC * w0).roundToInt()
    val py = (MARGIN_FRAC * h0).roundToInt()
    val padArgb = (0xFF shl 24) or (paper[2] shl 16) or (paper[1] shl 8) or paper[0]
    val paddedW = w0 + 2 * px
    val paddedH = h0 + 2 * py
    if (paddedW <= 0 || paddedH <= 0) return null
    val padded = IntArray(paddedW * paddedH) { padArgb }
    for (y in 0 until h0) {
      System.arraycopy(page, y * w0, padded, (y + py) * paddedW + px, w0)
    }
    @Suppress("UNUSED_VALUE")
    work = null
    // Grid inference at the capped size (the grid is resolution-free).
    val (cw, ch) = UvDocDewarper.cappedSize(paddedW, paddedH)
    if (cw <= 0 || ch <= 0) return null
    val sample = if (cw == paddedW && ch == paddedH) {
      infer.infer(padded, cw, ch)
    } else {
      infer.infer(UvDocDewarper.downscaleBilinear(padded, paddedW, paddedH, cw, ch), cw, ch)
    } ?: return null
    if (sample.gw < 8 || sample.gh < 8) return null
    if (sample.grid.size != sample.gw * sample.gh * 2) return null
    val field = GridField(sample.grid, sample.gw, sample.gh, paddedW, paddedH)
    val row = DoubleArray(paddedW * 2)
    // Pass 1: mask counts in output space (source inside the ORIGINAL
    // unexpanded quad, the central rect, `output_mask` formula) + the
    // tau rectangle rule. No remap back (L70).
    val rx0 = px.toDouble()
    val ry0 = py.toDouble()
    val rx1 = (px + w0).toDouble()
    val ry1 = (py + h0).toDouble()
    val rowCnt = IntArray(paddedH)
    val colCnt = IntArray(paddedW)
    var inside = 0L
    for (y in 0 until paddedH) {
      field.rowInto(y, row)
      for (x in 0 until paddedW) {
        val sx = maskCoord(row[x * 2], paddedW)
        val sy = maskCoord(row[x * 2 + 1], paddedH)
        if (sx >= rx0 && sx <= rx1 && sy >= ry0 && sy <= ry1) {
          rowCnt[y]++
          colCnt[x]++
          inside++
        }
      }
    }
    val maskFrac = inside.toDouble() / (paddedW.toLong() * paddedH)
    val box = axisCropFromCounts(rowCnt, colCnt, paddedW, paddedH, TAU) ?: return null
    if (!validCropBox(box, paddedW, paddedH)) return null
    // Pass 2: remap only the crop box (GridSample align_corners=1 taps)
    // and measure how much of the original page it samples (JD-A-010).
    val bw = box[2] - box[0]
    val bh = box[3] - box[1]
    val cellsX = minOf(COVERAGE_CELLS, w0)
    val cellsY = minOf(COVERAGE_CELLS, h0)
    val occupied = BooleanArray(cellsX * cellsY)
    var covered = 0
    val out = IntArray(bw * bh)
    for (y in 0 until bh) {
      field.rowInto(box[1] + y, row)
      for (x in 0 until bw) {
        val gx = row[(box[0] + x) * 2]
        val gy = row[(box[0] + x) * 2 + 1]
        val sx = sampleCoord(gx, paddedW)
        val sy = sampleCoord(gy, paddedH)
        out[y * bw + x] = sampleBilinear(padded, paddedW, paddedH, sx, sy)
        if (sx >= rx0 && sx <= rx1 && sy >= ry0 && sy <= ry1) {
          val cx = ((sx - rx0) * cellsX / w0).toInt().coerceIn(0, cellsX - 1)
          val cy = ((sy - ry0) * cellsY / h0).toInt().coerceIn(0, cellsY - 1)
          val k = cy * cellsX + cx
          if (!occupied[k]) {
            occupied[k] = true
            covered++
          }
        }
      }
    }
    if (covered.toDouble() / occupied.size < MIN_SOURCE_COVERAGE) return null
    val totalMs = (System.nanoTime() - t0) / 1_000_000
    return Flattened(out, bw, bh, box, maskFrac, paper, sample.inferMs, totalMs)
  }
}
