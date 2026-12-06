package app.tauri.capture.ml

import java.io.File
import kotlin.math.roundToInt

/**
 * T12 B S5/S6/S9: UVDoc page dewarp (ADVANCED tier, `uvdoc`).
 *
 * Faithful Kotlin port of `scripts/uvdoc/run.py` (itself a port of
 * paddlex 3.7.2 `WarpRunnerPredictor` + `UVDocNet.forward`,
 * Apache-2.0):
 *
 * - pre: BGR uint8 HWC -> float32 x (1/255), CHW, batch. NO resize, no
 *   mean/std (mirrors `uvdoc_pre`).
 * - model: the net resamples internally and returns the RECTIFIED image
 *   itself (`fetch_name_0`, 3ch, same HxW as the input, values in
 *   [0,1]) — not a sampling grid, so no manual remap is needed or
 *   possible (verified by graph audit, `results.md` §2).
 * - post: squeeze -> HWC -> x255 -> BGR2RGB -> uint8 (mirrors
 *   `uvdoc_post` / `DocTrPostProcess`).
 *
 * The dewarp input is the current derived page warp capped at
 * [MAX_SIDE] px long side (an uncapped 12 MP phone frame would need
 * ~1 GB: `results.md` §3). Output pixels are resampled source pixels
 * by construction (plus zero padding out of bounds); the original file
 * is only read, the derived file is a new JPEG. Never throws: every
 * failure (bad input, missing ORT, unreadable weights, inference
 * error) yields null and the caller keeps the geometric edit.
 */
class UvDocDewarper(
  val modelFile: File,
  val modelId: String,
  val modelVersion: String,
  val modelSha256: String
) {

  /**
   * Rectified pixels (ARGB, row-major) at the capped warp size.
   * [inferMs] times the `OnnxEngine.infer` call only (T36 S8: the
   * legacy-weights flatten logs it like the grid path does).
   */
  data class Dewarped(val pixels: IntArray, val w: Int, val h: Int, val inferMs: Long)

  /**
   * Dewarps one page warp ([argb]/[w]/[h], e.g. the current derived
   * page). Returns the rectified pixels or null (never throws).
   */
  fun dewarp(argb: IntArray, w: Int, h: Int): Dewarped? {
    return try {
      if (w <= 0 || h <= 0 || argb.size < w * h) return null
      val (cw, ch) = cappedSize(w, h)
      if (cw <= 0 || ch <= 0) return null
      val scaled = if (cw == w && ch == h) argb.copyOf(w * h) else downscaleBilinear(argb, w, h, cw, ch)
      val input = uvdocPre(scaled, cw, ch)
      // T36 S8: time the inference itself (like `inferGrid`), so the
      // legacy-weights flatten logs a real inference ms.
      val t0 = System.nanoTime()
      when (
        val out = OnnxEngine.infer(
          modelId = modelId,
          modelFile = modelFile,
          expectedSha256 = modelSha256,
          inputs = listOf(OnnxEngine.TensorInput(INPUT_NAME, input, longArrayOf(1L, 3L, ch.toLong(), cw.toLong()))),
          outputNames = listOf(OUTPUT_NAME)
        )
      ) {
        is OnnxEngine.Outcome.Err -> null
        is OnnxEngine.Outcome.Ok -> {
          val tensor = out.value.firstOrNull() ?: return null
          if (tensor.data.size != 3 * cw * ch) return null
          Dewarped(uvdocPost(tensor.data, cw, ch), cw, ch, (System.nanoTime() - t0) / 1_000_000)
        }
      }
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * T30-B S5: runs the grid model on one upright page warp and returns
   * the normalized sampling grid ([GRID_GH] x [GRID_GW], x fastest,
   * channels x, y) for the full-resolution A7 remap
   * (`PageDewarpA7.flattenPage`). The input is capped at [MAX_SIDE]
   * (the grid itself is resolution-free); null on any failure.
   */
  fun inferGrid(argb: IntArray, w: Int, h: Int): PageDewarpA7.GridSample? {
    return try {
      if (w <= 0 || h <= 0 || argb.size < w * h) return null
      val (cw, ch) = cappedSize(w, h)
      if (cw <= 0 || ch <= 0) return null
      // JD-B-001: `uvdocPre` only reads, so no defensive full copy.
      val input = uvdocPre(if (cw == w && ch == h) argb else downscaleBilinear(argb, w, h, cw, ch), cw, ch)
      val t0 = System.nanoTime()
      when (
        val out = OnnxEngine.infer(
          modelId = modelId,
          modelFile = modelFile,
          expectedSha256 = modelSha256,
          inputs = listOf(OnnxEngine.TensorInput(INPUT_NAME, input, longArrayOf(1L, 3L, ch.toLong(), cw.toLong()))),
          outputNames = listOf(GRID_OUTPUT_NAME)
        )
      ) {
        is OnnxEngine.Outcome.Err -> null
        is OnnxEngine.Outcome.Ok -> {
          val tensor = out.value.firstOrNull() ?: return null
          val shape = tensor.shape
          if (shape.size != 4 || shape[0] != 1L || shape[1] != 2L) return null
          val gh = shape[2].toInt()
          val gw = shape[3].toInt()
          if (gh < 8 || gw < 8) return null
          if (tensor.data.size != 2 * gh * gw) return null
          val grid = DoubleArray(2 * gh * gw)
          val plane = gh * gw
          for (y in 0 until gh) {
            for (x in 0 until gw) {
              grid[(y * gw + x) * 2] = tensor.data[y * gw + x].toDouble()
              grid[(y * gw + x) * 2 + 1] = tensor.data[plane + y * gw + x].toDouble()
            }
          }
          PageDewarpA7.GridSample(grid, gw, gh, (System.nanoTime() - t0) / 1_000_000)
        }
      }
    } catch (_: Throwable) {
      null
    }
  }

  companion object {
    const val INPUT_NAME = "image"
    const val OUTPUT_NAME = "fetch_name_0"
    /**
     * T30-B S5: normalized backward sampling grid of the grid-exposing
     * UVDoc weights (`uvdoc-grid-entropia`, revision `8d5f0e6`): [1,2,45,31]
     * NCHW, channels x, y in [-1,1]. JD-A-005: the graph upsamples it
     * with `Resize(align_corners)` and samples with
     * `GridSample(align_corners=1)` (-1/+1 = first/last pixel centers). The legacy `3bcf535` weights
     * lack this output (manual flatten keeps using `OUTPUT_NAME` alone).
     */
    const val GRID_OUTPUT_NAME = "p2o.pd_op.add.41.0"

    /** T30-B: revision of the grid-exposing weights (mirrors the catalog). */
    const val GRID_MODEL_VERSION = "8d5f0e6"

    /**
     * Long-side cap for the dewarp input (px, `results.md` §3: ~2 MP
     * at 1600 px keeps desktop peak RSS near 420 MB; uncapped phone
     * frames would need ~1 GB). Smaller warps pass through unchanged.
     */
    const val MAX_SIDE = 1600

    /**
     * Capped size keeping the aspect (never upscales, never below
     * 1 px per side).
     */
    fun cappedSize(w: Int, h: Int, maxSide: Int = MAX_SIDE): Pair<Int, Int> {
      if (w <= 0 || h <= 0) return Pair(0, 0)
      if (maxOf(w, h) <= maxSide) return Pair(w, h)
      val scale = maxSide.toDouble() / maxOf(w, h)
      return Pair(
        maxOf(1, (w * scale).roundToInt()),
        maxOf(1, (h * scale).roundToInt())
      )
    }

    /**
     * `uvdoc_pre`: ARGB int array -> BGR/255 CHW float32 (batch dim is
     * carried by the tensor shape, like `x[None]` in the Python port).
     */
    fun uvdocPre(argb: IntArray, w: Int, h: Int): FloatArray {
      require(w > 0 && h > 0 && argb.size >= w * h) { "bad image $w x $h" }
      val out = FloatArray(3 * w * h)
      val plane = w * h
      for (i in 0 until w * h) {
        val px = argb[i]
        out[i] = ((px and 0xFF).toFloat() / 255.0f)
        out[plane + i] = (((px shr 8) and 0xFF).toFloat() / 255.0f)
        out[2 * plane + i] = (((px shr 16) and 0xFF).toFloat() / 255.0f)
      }
      return out
    }

    /**
     * `uvdoc_post`: NCHW (N=1) float32 in [0,1], BGR channel order like
     * the net emits -> ARGB uint8 (BGR2RGB + x255 + clip, like
     * `DocTrPostProcess`).
     */
    fun uvdocPost(data: FloatArray, w: Int, h: Int): IntArray {
      require(w > 0 && h > 0 && data.size == 3 * w * h) { "bad output ${data.size} for $w x $h" }
      val plane = w * h
      val out = IntArray(w * h)
      for (i in 0 until w * h) {
        val b = (data[i] * 255.0f).roundToInt().coerceIn(0, 255)
        val g = (data[plane + i] * 255.0f).roundToInt().coerceIn(0, 255)
        val r = (data[2 * plane + i] * 255.0f).roundToInt().coerceIn(0, 255)
        out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
      }
      return out
    }

    /** Bilinear ARGB downscale (the cap path; small warps skip it). */
    internal fun downscaleBilinear(src: IntArray, w: Int, h: Int, dw: Int, dh: Int): IntArray {
      require(w > 0 && h > 0 && dw > 0 && dh > 0 && src.size >= w * h) { "bad resize" }
      val out = IntArray(dw * dh)
      val sx = w.toDouble() / dw
      val sy = h.toDouble() / dh
      for (y in 0 until dh) {
        val fy = ((y + 0.5) * sy - 0.5).coerceIn(0.0, (h - 1).toDouble())
        val y0 = fy.toInt().coerceIn(0, h - 1)
        val y1 = (y0 + 1).coerceIn(0, h - 1)
        val wy = fy - y0
        for (x in 0 until dw) {
          val fx = ((x + 0.5) * sx - 0.5).coerceIn(0.0, (w - 1).toDouble())
          val x0 = fx.toInt().coerceIn(0, w - 1)
          val x1 = (x0 + 1).coerceIn(0, w - 1)
          val wx = fx - x0
          var r = 0.0
          var g = 0.0
          var b = 0.0
          val w00 = (1 - wx) * (1 - wy)
          val w10 = wx * (1 - wy)
          val w01 = (1 - wx) * wy
          val w11 = wx * wy
          val p00 = src[y0 * w + x0]
          val p10 = src[y0 * w + x1]
          val p01 = src[y1 * w + x0]
          val p11 = src[y1 * w + x1]
          r += w00 * ((p00 shr 16) and 0xFF) + w10 * ((p10 shr 16) and 0xFF) +
            w01 * ((p01 shr 16) and 0xFF) + w11 * ((p11 shr 16) and 0xFF)
          g += w00 * ((p00 shr 8) and 0xFF) + w10 * ((p10 shr 8) and 0xFF) +
            w01 * ((p01 shr 8) and 0xFF) + w11 * ((p11 shr 8) and 0xFF)
          b += w00 * (p00 and 0xFF) + w10 * (p10 and 0xFF) +
            w01 * (p01 and 0xFF) + w11 * (p11 and 0xFF)
          out[y * dw + x] = (0xFF shl 24) or
            (r.roundToInt().coerceIn(0, 255) shl 16) or
            (g.roundToInt().coerceIn(0, 255) shl 8) or
            b.roundToInt().coerceIn(0, 255)
        }
      }
      return out
    }
  }
}
