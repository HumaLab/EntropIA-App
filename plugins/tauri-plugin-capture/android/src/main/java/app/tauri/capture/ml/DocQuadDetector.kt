/*
 * Copyright 2026 Christian Kierdorf
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * MODIFIED for EntropIA App (2026-11): Kotlin port of the DocQuad
 * pre/post-processing, adapted from MakeACopy's DocQuadDetector,
 * DocQuadPostprocessor, DocQuadLetterbox and DocQuadScore (Apache-2.0,
 * https://github.com/egdels/makeacopy). Changes: pure-Kotlin ARGB
 * preprocessing (no Bitmap/Canvas, JVM-testable), inference through the
 * shared OnnxEngine (CPU .ort file, sha256-verified), output in
 * normalized detection-frame coordinates for AutoCorrect's P4 hull
 * policy. The preprocessing matches the training setup (RGB 0..1 NCHW
 * float32, PIL-BILINEAR-equivalent resize, black 256x256 letterbox) and
 * the postprocessing mirrors `scripts/ml-bench/run_neural.py` (itself a
 * Python port of the same reference pipeline), including the
 * REFINE_5X5_QUADRATIC peaks, the PCA mask quad, the corners-vs-mask
 * path choice and `confidence = minPeakProb * cornerMaskIou`.
 */
package app.tauri.capture.ml

import app.tauri.capture.AutoCorrect
import app.tauri.capture.EditMath
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * T5/T6 S2,S4-S6: DocQuadNet-256 page-corner detector (D6 revisited).
 *
 * Model contract (T25 v4 `docquadnet256-entropia-v4.onnx`, Apache-2.0,
 * derivative of the v3 retrain of makeacopy
 * `docquadnet256_trained_opset17.ort` on the user-annotated ground
 * truth): input `input` [1,3,256,256]
 * float32 RGB 0..1 NCHW, outputs `corner_heatmaps` [1,4,64,64] (logits)
 * and `mask_logits` [1,1,64,64] (logits). Same I/O contract as the
 * previous `.ort` weights; only the container changed (`.onnx` loads
 * through the same `OnnxEngine` session path, no extension assumptions).
 *
 * [predict] runs on the same detection input the classic pipeline uses
 * and returns the quad in normalized 0..1 detection-frame coordinates
 * (TL, TR, BR, BL) with the agreement confidence. It never throws:
 * ORT missing, file unreadable, shape mismatch or inference failure all
 * yield null (the AutoCorrect caller then treats the model as absent).
 */
class DocQuadDetector(
  val modelFile: File,
  val modelId: String,
  val modelVersion: String,
  val modelSha256: String
) : AutoCorrect.CornerModel {

  override fun predict(argb: IntArray, w: Int, h: Int): AutoCorrect.CornerGuess? {
    return try {
      if (w <= 1 || h <= 1 || argb.size < w * h) return null
      val (input, lb) = preprocess(argb, w, h)
      when (
        val out = OnnxEngine.infer(
          modelId = modelId,
          modelFile = modelFile,
          expectedSha256 = modelSha256,
          inputs = listOf(OnnxEngine.TensorInput(INPUT_NAME, input, longArrayOf(1L, 3L, SIZE.toLong(), SIZE.toLong()))),
          outputNames = listOf(OUTPUT_HEAT, OUTPUT_MASK)
        )
      ) {
        is OnnxEngine.Outcome.Err -> null
        is OnnxEngine.Outcome.Ok -> {
          if (out.value.size < 2) return null
          val heat = out.value[0]
          val mask = out.value[1]
          if (heat.data.size != 4 * GRID * GRID || mask.data.size != GRID * GRID) return null
          val post = postprocess(heat.data, mask.data, lb)
          val quad = post.chosen256.map { p ->
            EditMath.NPoint(((p[0] - lb.ox) / lb.scale) / (w - 1), ((p[1] - lb.oy) / lb.scale) / (h - 1))
          }
          AutoCorrect.CornerGuess(
            quad = quad,
            confidence = post.confidence,
            modelId = modelId,
            modelVersion = modelVersion,
            modelSha256 = modelSha256
          )
        }
      }
    } catch (_: Throwable) {
      null
    }
  }

  companion object {
    const val INPUT_NAME = "input"
    const val OUTPUT_HEAT = "corner_heatmaps"
    const val OUTPUT_MASK = "mask_logits"
    const val SIZE = 256
    const val GRID = 64

    /** Letterbox geometry mapping the source frame into the 256 square. */
    data class Letterbox(
      val scale: Double,
      val ox: Double,
      val oy: Double,
      val sw: Int,
      val sh: Int,
      val srcW: Int,
      val srcH: Int
    )

    /**
     * Scale + offsets centering the source frame in the 256 square
     * (aspect kept; mirrors `run_neural.py:letterbox` and
     * `DocQuadLetterbox.create`). Offsets stay fractional here; the
     * paste rounds them, the inverse maps with the fractions.
     */
    fun letterboxOf(w: Int, h: Int): Letterbox {
      require(w > 0 && h > 0) { "bad image $w x $h" }
      val s = minOf(SIZE.toDouble() / w, SIZE.toDouble() / h)
      val sw = maxOf(1, (w * s).roundToInt())
      val sh = maxOf(1, (h * s).roundToInt())
      return Letterbox(s, (SIZE - w * s) / 2.0, (SIZE - h * s) / 2.0, sw, sh, w, h)
    }

    /**
     * RGB 0..1 NCHW float32 over a black 256x256 canvas. The resize is
     * the shared PIL-BILINEAR-equivalent filter (same convention as
     * [DocOrientationClassifier]: horizontal pass rounded to uint8 like
     * Pillow), pasted at the rounded letterbox offsets.
     */
    fun preprocess(argb: IntArray, w: Int, h: Int): Pair<FloatArray, Letterbox> {
      require(w > 0 && h > 0 && argb.size >= w * h) { "bad image $w x $h" }
      val lb = letterboxOf(w, h)
      val small = DocOrientationClassifier.resizePillowBilinear(argb, w, h, lb.sw, lb.sh)
      val ox = lb.ox.roundToInt().coerceIn(0, SIZE - lb.sw)
      val oy = lb.oy.roundToInt().coerceIn(0, SIZE - lb.sh)
      val out = FloatArray(3 * SIZE * SIZE)
      val plane = SIZE * SIZE
      val smallPlane = lb.sw * lb.sh
      for (c in 0 until 3) {
        for (y in 0 until lb.sh) {
          for (x in 0 until lb.sw) {
            out[c * plane + (oy + y) * SIZE + (ox + x)] = small[c * smallPlane + y * lb.sw + x]
          }
        }
      }
      return Pair(out, lb)
    }

    // ---- postprocessing math (pure, JVM-testable; mirrors run_neural.py) ----

    internal fun sigmoid(x: Double): Double = 1.0 / (1.0 + exp(-x))

    private fun heatAt(heat: FloatArray, c: Int, y: Int, x: Int): Double =
      heat[c * GRID * GRID + y * GRID + x].toDouble()

    /** Argmax cell of one heatmap channel. Triple(x, y, maxLogit). */
    internal fun argmax(heat: FloatArray, c: Int): Triple<Int, Int, Double> {
      var bx = 0
      var by = 0
      var best = Double.NEGATIVE_INFINITY
      for (y in 0 until GRID) {
        for (x in 0 until GRID) {
          val v = heatAt(heat, c, y, x)
          if (v > best) {
            best = v
            bx = x
            by = y
          }
        }
      }
      return Triple(bx, by, best)
    }

    /**
     * REFINE_5X5_QUADRATIC subpixel peak in 256-space: parabolic 1D fits
     * around the argmax when well-formed, else a softmax-weighted
     * centroid over the clipped 5x5 window.
     */
    internal fun refine5x5(heat: FloatArray, c: Int): DoubleArray {
      val (bx, by, _) = argmax(heat, c)
      var dx = 0.0
      var dy = 0.0
      var okx = false
      var okY = false
      if (bx in 1 until GRID - 1) {
        val l = heatAt(heat, c, by, bx - 1)
        val c0 = heatAt(heat, c, by, bx)
        val r = heatAt(heat, c, by, bx + 1)
        val den = l - 2 * c0 + r
        if (den < -1e-12) {
          dx = (0.5 * (l - r) / den).coerceIn(-0.5, 0.5)
          okx = true
        }
      }
      if (by in 1 until GRID - 1) {
        val t = heatAt(heat, c, by - 1, bx)
        val c0 = heatAt(heat, c, by, bx)
        val b = heatAt(heat, c, by + 1, bx)
        val den = t - 2 * c0 + b
        if (den < -1e-12) {
          dy = (0.5 * (t - b) / den).coerceIn(-0.5, 0.5)
          okY = true
        }
      }
      if (okx || okY) return doubleArrayOf((bx + 0.5 + dx) * 4.0, (by + 0.5 + dy) * 4.0)
      val x0 = maxOf(0, bx - 2)
      val x1 = minOf(GRID - 1, bx + 2)
      val y0 = maxOf(0, by - 2)
      val y1 = minOf(GRID - 1, by + 2)
      var m = Double.NEGATIVE_INFINITY
      for (y in y0..y1) for (x in x0..x1) m = maxOf(m, heatAt(heat, c, y, x))
      var sw = 0.0
      var sx = 0.0
      var sy = 0.0
      for (y in y0..y1) {
        for (x in x0..x1) {
          val wgt = exp(heatAt(heat, c, y, x) - m)
          sw += wgt
          sx += wgt * (x + 0.5)
          sy += wgt * (y + 0.5)
        }
      }
      if (!(sw > 0.0)) return doubleArrayOf((bx + 0.5) * 4.0, (by + 0.5) * 4.0)
      return doubleArrayOf(sx / sw * 4.0, sy / sw * 4.0)
    }

    private fun orient(ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double): Double =
      (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

    private fun onSeg(ax: Double, ay: Double, bx: Double, by: Double, px: Double, py: Double, eps: Double = 1e-9): Boolean =
      abs(orient(ax, ay, bx, by, px, py)) <= eps &&
        minOf(ax, bx) - eps <= px && px <= maxOf(ax, bx) + eps &&
        minOf(ay, by) - eps <= py && py <= maxOf(ay, by) + eps

    private fun sign(v: Double, eps: Double = 1e-9): Int =
      if (abs(v) <= eps) 0 else if (v > 0) 1 else -1

    private fun segInt(a: DoubleArray, b: DoubleArray, c: DoubleArray, d: DoubleArray): Boolean {
      val o1 = orient(a[0], a[1], b[0], b[1], c[0], c[1])
      val o2 = orient(a[0], a[1], b[0], b[1], d[0], d[1])
      val o3 = orient(c[0], c[1], d[0], d[1], a[0], a[1])
      val o4 = orient(c[0], c[1], d[0], d[1], b[0], b[1])
      val s = intArrayOf(sign(o1), sign(o2), sign(o3), sign(o4))
      if (s[0] == 0 && onSeg(a[0], a[1], b[0], b[1], c[0], c[1])) return true
      if (s[1] == 0 && onSeg(a[0], a[1], b[0], b[1], d[0], d[1])) return true
      if (s[2] == 0 && onSeg(c[0], c[1], d[0], d[1], a[0], a[1])) return true
      if (s[3] == 0 && onSeg(c[0], c[1], d[0], d[1], b[0], b[1])) return true
      return (s[0] != s[1]) && (s[2] != s[3])
    }

    internal fun selfIntersects(q: List<DoubleArray>): Boolean =
      segInt(q[0], q[1], q[2], q[3]) || segInt(q[1], q[2], q[3], q[0])

    internal fun isConvex(q: List<DoubleArray>): Boolean {
      var s = 0
      for (i in 0 until 4) {
        val cr = orient(q[i][0], q[i][1], q[(i + 1) % 4][0], q[(i + 1) % 4][1], q[(i + 2) % 4][0], q[(i + 2) % 4][1])
        if (abs(cr) <= 1e-9) return false
        val sgn = if (cr > 0) 1 else -1
        if (s == 0) s = sgn else if (s != sgn) return false
      }
      return true
    }

    private fun oob1d(v: Double, lo: Double, hi: Double): Double =
      if (v < lo) lo - v else if (v > hi) v - hi else 0.0

    internal fun oobSum(q: List<DoubleArray>, w: Double = 256.0, h: Double = 256.0, tol: Double = 2.0): Double =
      q.sumOf { p -> oob1d(p[0], -tol, w - 1 + tol) + oob1d(p[1], -tol, h - 1 + tol) }

    internal fun oobMax(q: List<DoubleArray>, w: Double = 256.0, h: Double = 256.0, tol: Double = 2.0): Double =
      q.maxOf { p -> oob1d(p[0], -tol, w - 1 + tol) + oob1d(p[1], -tol, h - 1 + tol) }

    internal fun areaAbs(q: List<DoubleArray>): Double {
      var sum = 0.0
      for (i in 0 until 4) sum += q[i][0] * q[(i + 1) % 4][1] - q[(i + 1) % 4][0] * q[i][1]
      return abs(sum) / 2.0
    }

    internal fun edgeMinMax(q: List<DoubleArray>): Pair<Double, Double> {
      var emin = Double.POSITIVE_INFINITY
      var emax = 0.0
      for (i in 0 until 4) {
        val d = sqrt(
          (q[i][0] - q[(i + 1) % 4][0]) * (q[i][0] - q[(i + 1) % 4][0]) +
            (q[i][1] - q[(i + 1) % 4][1]) * (q[i][1] - q[(i + 1) % 4][1])
        )
        if (d < emin) emin = d
        if (d > emax) emax = d
      }
      return Pair(emin, emax)
    }

    /**
     * Geometry penalty of a 256-space quad (lower is better; >= 1e4 is
     * implausible, >= 1e5 is severe): out-of-bounds, self-intersection,
     * non-convexity, degenerate area, short edges, extreme aspect.
     */
    internal fun quadPenaltyGeom(q: List<DoubleArray>?): Double {
      if (q == null || q.size != 4 || q.any { it.size != 2 }) return 1e6
      if (q.any { !it[0].isFinite() || !it[1].isFinite() }) return 1e6
      var pen = 0.0
      val oob = oobSum(q)
      if (oob > 0) pen += oob * 10.0
      val om = oobMax(q)
      if (om > 16.0) pen += 1e5 + (om - 16.0) * 1000.0
      if (selfIntersects(q)) pen += 1e6
      if (!isConvex(q)) pen += 1e6
      if (!(areaAbs(q) > 1.0)) pen += 1e6
      val (emin, emax) = edgeMinMax(q)
      if (emin < 8.0) pen += (8.0 - emin) * 1000.0
      val r = emax / maxOf(emin, 1e-9)
      if (r > 25.0) pen += (r - 25.0) * 100.0
      return pen
    }

    private fun pointInPolyInclusive(q: List<DoubleArray>, px: Double, py: Double): Boolean {
      for (i in 0 until 4) {
        val j = (i + 1) % 4
        if (onSeg(q[i][0], q[i][1], q[j][0], q[j][1], px, py)) return true
      }
      var inside = false
      val pairs = arrayOf(intArrayOf(0, 3), intArrayOf(1, 0), intArrayOf(2, 1), intArrayOf(3, 2))
      for ((ii, jj) in pairs) {
        val xi = q[ii][0]
        val yi = q[ii][1]
        val xj = q[jj][0]
        val yj = q[jj][1]
        if ((yi > py) != (yj > py) && px < (xj - xi) * (py - yi) / (yj - yi) + xi) inside = !inside
      }
      return inside
    }

    /**
     * Disagreement between the corner quad and the mask over the 8x8
     * sampling grid (x10 per cell), in 64-space.
     */
    internal fun maskDisagreement(q256: List<DoubleArray>, mask: FloatArray): Double {
      val q64 = q256.map { p -> doubleArrayOf(p[0] / 4.0, p[1] / 4.0) }
      var bad = 0
      for (gy in arrayOf(0, 8, 16, 24, 32, 40, 48, 56)) {
        for (gx in arrayOf(0, 8, 16, 24, 32, 40, 48, 56)) {
          val inQ = pointInPolyInclusive(q64, gx + 0.5, gy + 0.5)
          val inM = sigmoid(mask[gy * GRID + gx].toDouble()) > 0.5
          if (inQ != inM) bad++
        }
      }
      return bad * 10.0
    }

    /** Centroid-angle sort, rotated so the top-left (min x+y) comes first. */
    internal fun canonicalV1(pts: List<DoubleArray>): List<DoubleArray> {
      val cx = pts.sumOf { it[0] } / 4.0
      val cy = pts.sumOf { it[1] } / 4.0
      val order = (0 until 4).sortedWith(compareBy({ atan2(pts[it][1] - cy, pts[it][0] - cx) }, { it }))
      var tl = 0
      var best = Double.POSITIVE_INFINITY
      for (k in 0 until 4) {
        val v = pts[order[k]][0] + pts[order[k]][1]
        if (v < best || (v == best && k < tl)) {
          best = v
          tl = k
        }
      }
      return (0 until 4).map { i -> doubleArrayOf(pts[order[(tl + i) % 4]][0], pts[order[(tl + i) % 4]][1]) }
    }

    /**
     * Mask head to quad: oriented rectangle of the mask pixel cloud via
     * PCA, canonicalized, in 256-space. Falls back to the corner quad
     * (with [usedFallback]) for an empty/degenerate mask.
     */
    internal fun quadFromMask(mask: FloatArray, fallback: List<DoubleArray>): Pair<List<DoubleArray>, Boolean> {
      var maskCount = 0
      var sumX = 0.0
      var sumY = 0.0
      for (y in 0 until GRID) {
        for (x in 0 until GRID) {
          if (sigmoid(mask[y * GRID + x].toDouble()) > 0.5) {
            maskCount++
            sumX += x + 0.5
            sumY += y + 0.5
          }
        }
      }
      if (maskCount == 0) return Pair(fallback.map { doubleArrayOf(it[0], it[1]) }, true)
      val cx = sumX / maskCount
      val cy = sumY / maskCount
      if (!cx.isFinite() || !cy.isFinite()) return Pair(fallback.map { doubleArrayOf(it[0], it[1]) }, true)
      var sxx = 0.0
      var sxy = 0.0
      var syy = 0.0
      for (y in 0 until GRID) {
        for (x in 0 until GRID) {
          if (sigmoid(mask[y * GRID + x].toDouble()) > 0.5) {
            val dx = x + 0.5 - cx
            val dy = y + 0.5 - cy
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
          }
        }
      }
      sxx /= maskCount
      sxy /= maskCount
      syy /= maskCount
      val tr = sxx + syy
      if (!tr.isFinite() || tr < 1e-12) return Pair(fallback.map { doubleArrayOf(it[0], it[1]) }, true)
      val disc = sqrt(maxOf(0.0, tr * tr / 4 - (sxx * syy - sxy * sxy)))
      val lam1 = tr / 2 + disc
      var v1x: Double
      var v1y: Double
      if (abs(sxy) > 1e-12) {
        v1x = lam1 - syy
        v1y = sxy
      } else {
        if (sxx >= syy) {
          v1x = 1.0
          v1y = 0.0
        } else {
          v1x = 0.0
          v1y = 1.0
        }
      }
      val n = sqrt(v1x * v1x + v1y * v1y)
      if (n == 0.0 || !n.isFinite()) return Pair(fallback.map { doubleArrayOf(it[0], it[1]) }, true)
      v1x /= n
      v1y /= n
      val v2x = -v1y
      val v2y = v1x
      var umin = Double.POSITIVE_INFINITY
      var umax = Double.NEGATIVE_INFINITY
      var vmin = Double.POSITIVE_INFINITY
      var vmax = Double.NEGATIVE_INFINITY
      for (y in 0 until GRID) {
        for (x in 0 until GRID) {
          if (sigmoid(mask[y * GRID + x].toDouble()) > 0.5) {
            val dx = x + 0.5 - cx
            val dy = y + 0.5 - cy
            val u = dx * v1x + dy * v1y
            val v = dx * v2x + dy * v2y
            if (u < umin) umin = u
            if (u > umax) umax = u
            if (v < vmin) vmin = v
            if (v > vmax) vmax = v
          }
        }
      }
      if (!umin.isFinite() || !umax.isFinite() || !vmin.isFinite() || !vmax.isFinite() ||
        umax - umin < 1e-12 || vmax - vmin < 1e-12
      ) return Pair(fallback.map { doubleArrayOf(it[0], it[1]) }, true)
      val q64 = listOf(
        doubleArrayOf(cx + umax * v1x + vmax * v2x, cy + umax * v1y + vmax * v2y),
        doubleArrayOf(cx + umin * v1x + vmax * v2x, cy + umin * v1y + vmax * v2y),
        doubleArrayOf(cx + umin * v1x + vmin * v2x, cy + umin * v1y + vmin * v2y),
        doubleArrayOf(cx + umax * v1x + vmin * v2x, cy + umax * v1y + vmin * v2y)
      )
      return Pair(canonicalV1(q64).map { p -> doubleArrayOf(p[0] * 4.0, p[1] * 4.0) }, false)
    }

    /**
     * IoU on the 64x64 grid between the heatmap-corner quad and the
     * segmentation mask (logit > 0). The two heads are independent, so a
     * high agreement is strong evidence for a real document.
     */
    internal fun cornerMaskIou(corners256: List<DoubleArray>, mask: FloatArray): Double {
      val q = corners256.map { p -> doubleArrayOf(p[0] / 4.0, p[1] / 4.0) }
      var inter = 0
      var union = 0
      val xs = DoubleArray(4)
      for (y in 0 until GRID) {
        val cy = y + 0.5
        var n = 0
        for (i in 0 until 4) {
          val a = q[i]
          val b = q[(i + 1) % 4]
          if ((a[1] > cy) != (b[1] > cy)) {
            xs[n++] = a[0] + (cy - a[1]) * (b[0] - a[0]) / (b[1] - a[1])
          }
        }
        xs.sort(0, n)
        var k = 0
        var inside = false
        for (x in 0 until GRID) {
          val cx = x + 0.5
          while (k < n && xs[k] <= cx) {
            inside = !inside
            k++
          }
          val inMask = mask[y * GRID + x] > 0.0f
          if (inside && inMask) inter++
          if (inside || inMask) union++
        }
      }
      return if (union == 0) 0.0 else inter.toDouble() / union.toDouble()
    }

    /** True when any corner heatmap peak is diffuse (low peak-to-mean). */
    internal fun hasLowPeakMargin(heat: FloatArray): Boolean {
      for (c in 0 until 4) {
        var best = Double.NEGATIVE_INFINITY
        var sum = 0.0
        for (y in 0 until GRID) {
          for (x in 0 until GRID) {
            val v = heatAt(heat, c, y, x)
            sum += v
            if (v > best) best = v
          }
        }
        val mean = sum / (GRID * GRID)
        var sumSq = 0.0
        for (y in 0 until GRID) {
          for (x in 0 until GRID) {
            val d = heatAt(heat, c, y, x) - mean
            sumSq += d * d
          }
        }
        val std = sqrt(sumSq / (GRID * GRID))
        if (std > 1e-6 && (best - mean) / std < 5.0) return true
      }
      return false
    }

    internal fun minPeakProb(heat: FloatArray): Double {
      var min = 1.0
      for (c in 0 until 4) {
        var best = Double.NEGATIVE_INFINITY
        for (y in 0 until GRID) {
          for (x in 0 until GRID) {
            val v = heatAt(heat, c, y, x)
            if (v > best) best = v
          }
        }
        min = minOf(min, sigmoid(best))
      }
      return min
    }

    internal fun maxCornerDistance(a: List<DoubleArray>, b: List<DoubleArray>): Double {
      if (a.size != 4 || b.size != 4) return Double.MAX_VALUE
      var md = 0.0
      for (i in 0 until 4) {
        val d = sqrt((a[i][0] - b[i][0]) * (a[i][0] - b[i][0]) + (a[i][1] - b[i][1]) * (a[i][1] - b[i][1]))
        if (d > md) md = d
      }
      return md
    }

    /** Full postprocessing result (256-space quad + agreement metrics). */
    data class PostResult(
      val chosen256: List<DoubleArray>,
      val source: String,
      val confidence: Double,
      val minPeakProb: Double,
      val cornerMaskIou: Double,
      val maskCount: Int,
      val maskMean: Double,
      val maskFallback: Boolean,
      val suspicious: String?
    )

    /**
     * Corners-vs-mask path choice with the reference guardrails: the
     * mask quad wins only when the corner geometry is severely broken
     * (>= 1e5) or clearly worse (margin 50 with agreement within 32px);
     * a severe mask penalty (>= 1e5) or a wide disagreement (> 32px)
     * keeps the corners. Suspicious flags mirror the reference
     * (LOW_PEAK_MARGIN, MASK_DIFFUSE, MASK_FALLBACK_AND_PCORNER,
     * DISAGREE_64PX, GEOMETRY_IMPLAUSIBLE) but never gate here: the
     * P4 policy reads the confidence only (the analysis gate is
     * conf >= 0.5, and diffuse-peak flags fire on in-domain inputs too).
     */
    internal fun postprocess(heat: FloatArray, mask: FloatArray, lb: Letterbox): PostResult {
      val corners256 = (0 until 4).map { refine5x5(heat, it) }
      var cnt = 0
      var probSum = 0.0
      for (v in mask) {
        val p = sigmoid(v.toDouble())
        probSum += p
        if (p > 0.5) cnt++
      }
      val mean = probSum / mask.size
      val (mq, usedFb) = quadFromMask(mask, corners256)
      val pAGeom = quadPenaltyGeom(corners256)
      val pA = pAGeom + maskDisagreement(corners256, mask)
      val chosen: List<DoubleArray>
      val src: String
      if (usedFb) {
        chosen = corners256
        src = "CORNERS"
      } else {
        val pB = quadPenaltyGeom(mq)
        if (pAGeom >= 1e5 && pB < 1e5) {
          chosen = mq
          src = "MASK"
        } else if (pB >= 1e5) {
          chosen = corners256
          src = "CORNERS"
        } else {
          val md = maxCornerDistance(corners256, mq)
          if (md > 32.0) {
            chosen = corners256
            src = "CORNERS"
          } else if (pB < pAGeom - 50.0) {
            chosen = mq
            src = "MASK"
          } else {
            chosen = corners256
            src = "CORNERS"
          }
        }
      }
      val minPeak = minPeakProb(heat)
      val iou = cornerMaskIou(corners256, mask)
      val conf = minPeak * iou
      var susp: String? = null
      if (hasLowPeakMargin(heat)) {
        susp = "LOW_PEAK_MARGIN"
      } else if (mean > 0.45 && cnt < 100) {
        susp = "MASK_DIFFUSE"
      } else if (usedFb && pA >= 1e4) {
        susp = "MASK_FALLBACK_AND_PCORNER"
      } else if (!usedFb && src == "CORNERS") {
        val md = maxCornerDistance(chosen, mq)
        if (md > 64.0) susp = "DISAGREE_64PX"
      }
      if (susp == null) {
        val pen = if (src == "MASK") quadPenaltyGeom(mq) else pA
        if (pen >= 1e4) susp = "GEOMETRY_IMPLAUSIBLE"
      }
      return PostResult(chosen, src, conf, minPeak, iou, cnt, mean, usedFb, susp)
    }
  }
}
