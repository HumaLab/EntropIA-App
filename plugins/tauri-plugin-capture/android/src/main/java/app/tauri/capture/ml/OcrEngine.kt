package app.tauri.capture.ml

import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * T39 S4/S6/S8: PP-OCRv6 text recognition (optional `ocr` model,
 * candidate A of T38: v6 tiny det + v6 small rec, no textline
 * orientation classifier — T38 found it hurts the forms).
 *
 * Faithful Kotlin port of `scripts/ml-bench/ocr/ocr_pipeline.py`
 * (itself a port of the makeacopy Paddle pre/post-processing,
 * Apache-2.0):
 *
 * - detection resize: letterbox, black RGB canvas, long side capped at
 *   [DET_MAX_SIDE] px snapped to the [DET_STRIDE] px grid (T38 runs
 *   every candidate at 1536, not per-model `limit_side_len`);
 * - detection input: BGR photo -> RGB, ImageNet normalize, NCHW;
 * - DB post-process from the pinned det `inference.yml`
 *   (db_thresh 0.2, box_thresh 0.4, unclip_ratio 1.4, max 3000): flood
 *   fill on the stride-1 probability map (`fetch_name_0` has the
 *   letterbox size), oriented unclip for tilted components, axis
 *   unclip otherwise, de-letterbox + clamp, reading order top-then-left;
 * - recognition per line: perspective crop (white border), height 48
 *   with mipmap halving, width padded to stride 8, RGB /127.5-1;
 * - greedy CTC decode where the v6 rec head's trailing class
 *   (index `vocab.size`, i.e. len(dict)+1) is the SPACE (T38 L83
 *   finding: without mapping it the text comes out with no spaces).
 *
 * The character dictionary is NOT bundled: it is parsed at runtime
 * from the rec model's pinned `inference.yml` ([DICT_FILE_NAME],
 * `character_dict`) via [loadVocab], so the app ships whatever file
 * the official repo needs to decode and never an invented dict.
 * Like every engine here this never throws: any failure (bad input,
 * missing ORT, unreadable weights, inference error) yields null and
 * the caller rejects with the «No se pudo reconocer el texto» literal.
 */
class OcrEngine(
  val detFile: File,
  val detSha256: String,
  val recFile: File,
  val recSha256: String,
  /** `vocab[0]` is the blank; the trailing class (index `size`) is the space. */
  val vocab: List<String>,
  val modelId: String,
  val modelVersion: String,
  /** Provenance for the command receipt (both weights, see [combinedSha256]). */
  val modelSha256: String,
  /**
   * T47 S4: max lines per rec inference (default [REC_BATCH_SIZE],
   * chosen by desktop measurement on the 3 XFUND parity pages). 1
   * reproduces the old one-inference-per-line path bit for bit (same
   * tensor, same session); the gated test A/Bs both against 8.
   */
  val recBatchSize: Int = REC_BATCH_SIZE
) {

  /** One recognized line: text, detector mean probability, page-space TL,TR,BR,BL box. */
  data class Line(val text: String, val score: Float, val box: FloatArray)

  /**
   * Full-page result in the original image coordinates.
   *
   * T52 S4: [truncated] is true when the [REC_BUDGET_MS] wall-clock
   * budget stopped the recognition loop early or when
   * [MAX_BOXES_PER_PAGE] dropped detector boxes — [lines]/[text]
   * hold only the lines recognized before the stop (empty when the
   * budget tripped before the first batch), in reading order. The
   * plugin/log wiring reads this flag (out of this file's surface).
   */
  data class Result(
    val text: String,
    val lines: List<Line>,
    val width: Int,
    val height: Int,
    val detMs: Long,
    val recMs: Long,
    val ms: Long,
    val truncated: Boolean = false
  )

  /** One rec batch output: decoded rows with confidence plus its rec time. */
  private data class BatchRec(val rows: List<DecodedRow>, val recMs: Long)

  /**
   * Recognizes the text of one ARGB page ([w]x[h]). Null on any
   * failure, never throws.
   *
   * T52 S4/S8: after detection at most [MAX_BOXES_PER_PAGE] boxes run
   * (top detector scores, ties by area, reading order restored; when
   * the cap drops boxes [Result.truncated] is set so the UI partial
   * note stays accurate), the recognition loop stops at the
   * [budgetMs] wall-clock budget ([Result.truncated] then marks the
   * partial [Result], empty when the budget already tripped before
   * the first batch — e.g. detection alone exceeded it), and lines
   * whose recognition confidence falls below [REC_MIN_CONFIDENCE]
   * are dropped — same rule as PaddleOCR's TextRecognizer drop_score.
   * [nanoTime] is injectable only so tests can drive the budget with a
   * fake clock; production always passes the default.
   */
  fun recognize(
    argb: IntArray,
    w: Int,
    h: Int,
    budgetMs: Long = REC_BUDGET_MS,
    nanoTime: () -> Long = System::nanoTime
  ): Result? {
    return try {
      val t0 = nanoTime()
      if (w <= 0 || h <= 0 || argb.size < w * h) return null
      if (vocab.isEmpty() || vocab[0] != "") return null
      val (detInput, lb) = detPreprocess(argb, w, h)
      val tDet = nanoTime()
      val detOut = when (
        val out = OnnxEngine.infer(
          modelId = detEngineId(modelId),
          modelFile = detFile,
          expectedSha256 = detSha256,
          inputs = listOf(
            OnnxEngine.TensorInput(
              DET_INPUT_NAME, detInput,
              longArrayOf(1L, 3L, lb.dstH.toLong(), lb.dstW.toLong())
            )
          ),
          outputNames = listOf(DET_OUTPUT_NAME)
        )
      ) {
        is OnnxEngine.Outcome.Err -> return null
        is OnnxEngine.Outcome.Ok -> out.value.firstOrNull() ?: return null
      }
      val detMs = (nanoTime() - tDet) / 1_000_000
      // The det head upsamples back to the letterbox size (verified on
      // the bench: output shape == input HxW), so quads map back with
      // the letterbox scale/offset like the Python port does.
      if (detOut.shape.size != 4 || detOut.shape[0] != 1L || detOut.shape[1] != 1L ||
        detOut.shape[2].toInt() != lb.dstH || detOut.shape[3].toInt() != lb.dstW ||
        detOut.data.size != lb.dstW * lb.dstH
      ) {
        return null
      }
      // T52 S4: the cap drops silently without the flag below, so the
      // box-cap truncation travels into [Result.truncated] (the UI
      // partial note reads "too much text or took too long").
      val capped = capBoxesWithTruncation(dbPostprocess(detOut.data, lb.dstW, lb.dstH))
      val boxTruncated = capped.truncated
      val pageQuads = capped.boxes.map { q ->
        Quad(
          DoubleArray(4) { i -> ((q.xs[i] - lb.padX) / lb.scale).coerceIn(0.0, (w - 1).toDouble()) },
          DoubleArray(4) { i -> ((q.ys[i] - lb.padY) / lb.scale).coerceIn(0.0, (h - 1).toDouble()) },
          q.score
        )
      }
      var recMs = 0L
      // T47 S4: crop every line first (empty crops skipped exactly like
      // the old per-line loop), then recognize in width-sorted batches
      // of up to [recBatchSize] with one inference per batch.
      val jobs = pageQuads.mapNotNull { q ->
        val crop = quadCrop(argb, w, h, q)
        if (crop.w <= 0 || crop.h <= 0 || crop.pixels.isEmpty()) null
        else Pair(q, crop)
      }
      val widths = jobs.map { (_, crop) -> recScaledWidth(crop.w, crop.h) }
      val byJob = arrayOfNulls<Line>(jobs.size)
      // T52 S4: the batch loop runs under the wall-clock budget
      // ([runWithBudget]): when the budget trips, the lines decoded so
      // far are returned with [Result.truncated] set. A failed batch
      // still fails the whole recognition, like before.
      val budgeted = runWithBudget(
        buildRecBatches(widths, recBatchSize), t0, budgetMs, nanoTime
      ) { batch ->
        val n = batch.order.size
        if (n < 1) return@runWithBudget BatchRec(emptyList(), 0L)
        val rows = batch.order.map { idx ->
          val (_, crop) = jobs[idx]
          recPreprocess(crop.pixels, crop.w, crop.h)
        }
        val stacked = stackRecBatch(rows, batch.width)
        val tRec = nanoTime()
        // T48 S4/S8: the batched rec output [N,T,18710] stays in the
        // ORT native buffer: the CTC argmax/blank-collapse runs in
        // place over it (see [decodeRecRows]) instead of copying it
        // into a Java FloatArray, which threw OutOfMemoryError on the
        // S22 (L102: 61-76 MB copies, heap growth capped at 256 MB).
        // Only this rec path uses the in-place consumer; every other
        // model keeps OnnxEngine.infer unchanged.
        val decoded = when (
          val out = OnnxEngine.inferWithFirstOutput(
            modelId = recEngineId(modelId),
            modelFile = recFile,
            expectedSha256 = recSha256,
            inputs = listOf(
              OnnxEngine.TensorInput(
                REC_INPUT_NAME, stacked,
                longArrayOf(n.toLong(), 3L, REC_H.toLong(), batch.width.toLong())
              )
            ),
            outputName = REC_OUTPUT_NAME
          ) { buf, shape -> decodeRecRows(buf, shape, n, vocab, batch.order) }
        ) {
          is OnnxEngine.Outcome.Err -> return@runWithBudget null
          is OnnxEngine.Outcome.Ok -> out.value ?: return@runWithBudget null
        }
        BatchRec(decoded, (nanoTime() - tRec) / 1_000_000)
      } ?: return null
      val (batchRecs, truncated) = budgeted
      for (br in batchRecs) {
        recMs += br.recMs
        for (row in br.rows) {
          // T52 S4: PaddleOCR drop_score — a low-confidence line is a
          // hallucination (ruled blank pages, visual noise), not text.
          if (row.confidence < REC_MIN_CONFIDENCE) continue
          val (q, _) = jobs[row.index]
          byJob[row.index] = Line(
            row.text.trim(),
            q.score,
            floatArrayOf(
              q.xs[0].toFloat(), q.ys[0].toFloat(),
              q.xs[1].toFloat(), q.ys[1].toFloat(),
              q.xs[2].toFloat(), q.ys[2].toFloat(),
              q.xs[3].toFloat(), q.ys[3].toFloat()
            )
          )
        }
      }
      // Reading order restored: jobs follow pageQuads, nulls (none —
      // every job decodes — plus confidence-dropped lines) drop out
      // defensively.
      val lines = byJob.filterNotNull()
      Result(
        lines.joinToString("\n") { it.text },
        lines, w, h, detMs, recMs, (nanoTime() - t0) / 1_000_000, truncated || boxTruncated
      )
    } catch (_: Throwable) {
      null
    }
  }

  /** Detection quad in TL,TR,BR,BL order with the DB mean probability. */
  data class Quad(val xs: DoubleArray, val ys: DoubleArray, val score: Float)

  /** Letterbox geometry (mirrors `det_preprocess`). */
  data class Letterbox(
    val scale: Double,
    val padX: Double,
    val padY: Double,
    val dstW: Int,
    val dstH: Int
  )

  /** Perspective crop result (ARGB, row-major). */
  data class Crop(val pixels: IntArray, val w: Int, val h: Int)

  companion object {
    const val DET_INPUT_NAME = "x"
    const val DET_OUTPUT_NAME = "fetch_name_0"
    const val REC_INPUT_NAME = "x"
    const val REC_OUTPUT_NAME = "fetch_name_0"

    /** Pinned det `inference.yml` DB post-process (PP-OCRv6_tiny_det). */
    const val DB_THRESH = 0.2f
    const val BOX_THRESH = 0.4f
    const val UNCLIP_RATIO = 1.4f
    const val MAX_CANDIDATES = 3000

    /** Letterbox cap + grid (T38 runs every candidate at 1536). */
    const val DET_MAX_SIDE = 1536
    const val DET_STRIDE = 32

    /** Rec preprocessing (T38: height 48, width stride 8, min width 16). */
    const val REC_H = 48
    const val REC_STRIDE = 8
    const val REC_MIN_W = 16

    /**
     * Item 2 S4: cap on the rec input width. The T38 bench port runs
     * one crop at a time with no cap at all; upstream PaddleOCR
     * (`RecResizeImg`) instead fits every line into its [3,48,320]
     * input, shrinking wider lines down to 320 — copying that 320
     * would change the bench numbers, so production keeps bench
     * behavior up to this cap and only clamps pathological crops (a
     * full-width line a few px tall scales to thousands of px: the
     * tensor here is 3*48*width floats, so 4096 bounds it to ~2.3 MB
     * instead of growing without bound). Measured max on the three
     * XFUND parity pages is 1984 px, so bench CER parity is untouched
     * (the gated parity test pins it).
     */
    const val REC_MAX_W = 4096

    /** RGB ImageNet stats (the yml stores them B,G,R; the canvas is RGB). */
    val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    /** T38 S4: DB component floors (mirrors `ocr_pipeline.py`). */
    const val MIN_AREA = 16
    const val MIN_SIDE = 3
    const val THICKNESS_PERCENTILE = 0.9
    const val MIN_TILT_DEG = 0.3
    const val MAX_TILT_DEG = 30.0
    const val MIN_ELONGATION = 3.0

    /** File roles inside the `ocr` catalog entry (same dir, so distinct names). */
    const val DET_FILE_NAME = "pp-ocrv6-tiny-det.onnx"
    const val REC_FILE_NAME = "pp-ocrv6-small-rec.onnx"
    const val DICT_FILE_NAME = "pp-ocrv6-small-rec-inference.yml"

    /**
     * T50 S4: file roles inside the `ocr-fast` catalog entry (candidate
     * B of T38: same tiny det weights as `ocr`, the tiny rec net with
     * its own dictionary — the tiny dict holds 6904 entries vs 18708
     * for small, parsed from its own yml, never assumed). The det name
     * is shared on purpose (byte-identical weights); the rec/dict names
     * differ so the two installs never mix provenances.
     */
    const val FAST_REC_FILE_NAME = "pp-ocrv6-tiny-rec.onnx"
    const val FAST_DICT_FILE_NAME = "pp-ocrv6-tiny-rec-inference.yml"

    /**
     * T52 S4/S8: at most this many detector boxes run per page. The
     * T38 bench peaks at 111 boxes/page on 10 printed forms (mean 63);
     * 300 keeps ~2.7x headroom over any measured legit page while
     * bounding noisy photos (detector max_candidates is 3000) whose
     * thousands of junk boxes used to stall recognition with no time
     * bound. Selection is by detector score (ties by box area), then
     * reading order is restored — see [capBoxes].
     */
    const val MAX_BOXES_PER_PAGE = 300

    /**
     * T52 S4/S8: wall-clock budget for the whole [recognize] call
     * (detection plus the recognition loop), in milliseconds. The S22
     * (0.1.31, L105) reads a dense page (~40 lines) in ~6 s, so a
     * capped 300-box page fits in ~45 s on S22-class hardware while a
     * pathological photo cannot stall the queue forever. On expiry
     * [recognize] returns the lines decoded so far with
     * [Result.truncated] set. The budget is checked before each
     * batch, so an already-exhausted budget — e.g. detection alone
     * exceeded it — yields zero batches with [Result.truncated] set.
     * Never throws.
     */
    const val REC_BUDGET_MS = 45_000L

    /**
     * T52 S4/S8: minimum recognition confidence to keep a line — the
     * PaddleOCR TextRecognizer `drop_score` rule. PaddleOCR's default
     * is 0.5, but the T38 sweep (forms/handwritten/CATMuS + ruled
     * blank page, candidates A and B) shows 0.5 still emits 9/6 chars
     * on the blank page; 0.54 is the lowest measured threshold that
     * clears both blanks while forms/handwritten micro-CER move at
     * most +0.003 (forms even improve). See
     * scripts/ml-bench/ocr/{measure_drop,rescore_drop}.py.
     */
    const val REC_MIN_CONFIDENCE = 0.54f

    /**
     * T56 S4/S8: decode cap for `recognize_text` — the page is decoded
     * with its long side capped at 2560 px (inSampleSize + exact density
     * scale, EXIF baked like before), det+rec run on that, and the boxes
     * are mapped back to the original page coordinates (see
     * [decodeScales]/[mapBoxToOriginal]; Result keeps the original size).
     * Measured on the 20-page T38 sample (10 XFUND forms + 10 GERMANA,
     * candidates A/B, no-ori) through the production decode path
     * (`inSampleSize` decimation + the exact density scale, JVM twin
     * [emulateProductionDownscale], bench twin `scale_production_bgr`;
     * drop 0.0 and the production 0.54): 2560 leaves the 2339-px GERMANA
     * pages untouched (handwritten CER identical to full, both models and
     * both drops) and matches the 3508-px forms within +0.0002 (A drop0
     * 0.1200->0.1197, drop0.54 0.1189->0.1191; B drop0 0.1196->0.1193,
     * drop0.54 0.1188->0.1189); the synthetic 7016-px page (inSampleSize
     * 2, long side > 2x the cap) improves under the cap (A -0.0097,
     * B -0.0073, both drops). A 3060x4080 S22 page
     * (12.5 MP: 50 MB IntArray + ~48 MB Bitmap) becomes 1920x2560
     * (4.9 MP: ~20 MB + ~19 MB), saving ~60 MB peak and the L119 27 MB
     * OOM (heap 161/256 MB) with CER inside the budget for both models.
     */
    const val DECODE_MAX_LONG_EDGE = 2560

    /**
     * T56 S4: oriented page size from the raw EXIF dimensions — true when
     * the baked orientation swaps axes (transpose/90/transverse/270), false
     * otherwise. Pure; never throws (non-positive input passes through).
     */
    fun orientedSize(rawW: Int, rawH: Int, swapAxes: Boolean): Pair<Int, Int> =
      if (rawW <= 0 || rawH <= 0) Pair(rawW, rawH)
      else if (swapAxes) Pair(rawH, rawW) else Pair(rawW, rawH)

    /**
     * T57 S4/S8: production `inSampleSize` for a capped decode (mirrors
     * `CapturePlugin.decodeDownscaled` exactly): the largest power of two
     * with `longest / (sampleSize * 2) < longEdge` stopping the doubling,
     * so pages whose long side exceeds 2x the cap decimate by 2, 4, ...
     * while pages at/below 2x the cap keep 1 (density scale only). Long
     * arithmetic avoids any overflow; the result matches production on
     * every real page size. Pure; never throws (bad input yields 1).
     */
    fun productionSampleSize(longest: Int, longEdge: Int = DECODE_MAX_LONG_EDGE): Int {
      if (longest <= 0 || longEdge <= 0) return 1
      var sampleSize = 1
      while (longest.toLong() / (sampleSize.toLong() * 2) >= longEdge) sampleSize *= 2
      return sampleSize
    }

    /**
     * T57 S4/S8: expected decoded size of the production capped decode
     * for an [origW]x[origH] page (mirrors `decodeDownscaled` with
     * `exactLongEdge = true`): integer `inSampleSize` decimation first
     * (sampled dims are the ceil division, like production's
     * `(longest + sampleSize - 1) / sampleSize`), then the exact density
     * scale to [maxLongEdge] on the long side while the sampled page is
     * still over the cap (nearest px, half up). Pages whose sampled long
     * side already fits keep the sampled size — never an upscale. Lands
     * within 1 px of [downscaledSize] on every real page (the ceil is the
     * only difference); the back-mapping always uses the ACTUAL decoded
     * size ([decodeScales]), so this is for measurement allocation only.
     * Pure; never throws (bad input passes through, non-positive cap
     * means no scaling).
     */
    fun productionDecodedSize(origW: Int, origH: Int, maxLongEdge: Int = DECODE_MAX_LONG_EDGE): Pair<Int, Int> {
      if (origW <= 0 || origH <= 0 || maxLongEdge <= 0) return Pair(origW, origH)
      val longest = maxOf(origW, origH)
      if (longest <= maxLongEdge) return Pair(origW, origH)
      val sampleSize = productionSampleSize(longest, maxLongEdge)
      val sampledW = (origW + sampleSize - 1) / sampleSize
      val sampledH = (origH + sampleSize - 1) / sampleSize
      if (maxOf(sampledW, sampledH) <= maxLongEdge) return Pair(sampledW, sampledH)
      val scale = maxLongEdge.toDouble() / maxOf(sampledW, sampledH)
      return Pair(maxOf(1, Math.round(sampledW * scale).toInt()), maxOf(1, Math.round(sampledH * scale).toInt()))
    }

    /**
     * T57 S4/S8: one integer decimation step — averages each
     * [factor]x[factor] block (partial edge blocks average their actual
     * taps, half up), so a 2x step halves each axis with the ceil sizing
     * production's `(dim + sampleSize - 1) / sampleSize` uses. Solid
     * colors stay solid. Pure pixels in, pixels out; never throws (bad
     * input or a non-positive factor passes the input through).
     */
    fun boxDecimate(src: IntArray, w: Int, h: Int, factor: Int): Triple<IntArray, Int, Int> {
      if (w <= 0 || h <= 0 || src.size < w * h || factor <= 1) return Triple(src, w, h)
      return try {
        val dw = (w + factor - 1) / factor
        val dh = (h + factor - 1) / factor
        val out = IntArray(dw * dh)
        for (y in 0 until dh) {
          for (x in 0 until dw) {
            var r = 0L
            var g = 0L
            var b = 0L
            var n = 0L
            for (ky in 0 until factor) {
              val sy = y * factor + ky
              if (sy >= h) break
              for (kx in 0 until factor) {
                val sx = x * factor + kx
                if (sx >= w) break
                val px = src[sy * w + sx]
                r += ((px shr 16) and 0xFF)
                g += ((px shr 8) and 0xFF)
                b += (px and 0xFF)
                n++
              }
            }
            val d = maxOf(1L, n)
            out[y * dw + x] = (0xFF shl 24) or
              (((r + d / 2) / d).toInt().coerceIn(0, 255) shl 16) or
              (((g + d / 2) / d).toInt().coerceIn(0, 255) shl 8) or
              ((b + d / 2) / d).toInt().coerceIn(0, 255)
          }
        }
        Triple(out, dw, dh)
      } catch (_: Throwable) {
        Triple(src, w, h)
      }
    }

    /**
     * T57 S4/S8: JVM emulation of the production capped-decode pixel path
     * (`BitmapFactory`: `inSampleSize` decimation, then the exact density
     * scale; the EXIF bake is the caller's business — bench/test pages
     * carry no EXIF orientation). Step 1 averages each [sampleSize]x
     * [sampleSize] block ([boxDecimate]); step 2 resamples to
     * [productionDecodedSize] with the production bilinear kernel
     * ([UvDocDewarper.downscaleBilinear]). Emulation limits, documented:
     * BitmapFactory/Skia's exact subsample and density filters are
     * implementation-defined with no JVM equivalent (android.jar is
     * stubs), so pixels approximate production while sizes match it
     * exactly ([productionSampleSize] loop, ceil sampled dims, exact long
     * edge) — the CER parity is measured through THIS path, no longer
     * through a single-step resampler. Returns the input array itself
     * when no scaling applies. Pure pixels in, pixels out; never throws
     * (bad input passes through).
     */
    fun emulateProductionDownscale(
      argb: IntArray,
      w: Int,
      h: Int,
      maxLongEdge: Int = DECODE_MAX_LONG_EDGE
    ): Triple<IntArray, Int, Int> {
      if (w <= 0 || h <= 0 || argb.size < w * h || maxLongEdge <= 0) return Triple(argb, w, h)
      if (maxOf(w, h) <= maxLongEdge) return Triple(argb, w, h)
      val sampleSize = productionSampleSize(maxOf(w, h), maxLongEdge)
      val (sampled, sw, sh) = if (sampleSize > 1) boxDecimate(argb, w, h, sampleSize) else Triple(argb, w, h)
      val (dw, dh) = productionDecodedSize(w, h, maxLongEdge)
      if (sw == dw && sh == dh) return Triple(sampled, dw, dh)
      return try {
        Triple(UvDocDewarper.downscaleBilinear(sampled, sw, sh, dw, dh), dw, dh)
      } catch (_: Throwable) {
        Triple(sampled, sw, sh)
      }
    }

    /**
     * T57 S4: receipt page size — the original oriented size when the
     * decoder bounds pass knew it, the decoded size otherwise.
     * [usedDecodeFallback] is true exactly when the receipt falls back
     * to the decode size, so the caller logs it explicitly instead of
     * silently reporting decode-space boxes as original-space. Pure;
     * never throws (degenerate originals fall back, never poison).
     */
    data class ReceiptSize(val w: Int, val h: Int, val usedDecodeFallback: Boolean)

    /**
     * T57 S4: resolves the receipt size (see [ReceiptSize]). Pure;
     * never throws.
     */
    fun receiptSize(original: Pair<Int, Int>?, decodedW: Int, decodedH: Int): ReceiptSize {
      val ow = original?.first ?: 0
      val oh = original?.second ?: 0
      return if (ow > 0 && oh > 0) ReceiptSize(ow, oh, false)
      else ReceiptSize(decodedW, decodedH, true)
    }

    /**
     * T56 S4: expected decoded size for an [origW]x[origH] page with the
     * long side capped at [maxLongEdge] (aspect preserved, rounding to the
     * nearest px). Mirrors `decodeDownscaled(..., exactLongEdge = true)`:
     * pages at/below the cap keep their size, larger pages scale to
     * exactly the cap on the long side. Pure; never throws (bad input
     * passes through, non-positive cap means no scaling).
     */
    fun downscaledSize(origW: Int, origH: Int, maxLongEdge: Int = DECODE_MAX_LONG_EDGE): Pair<Int, Int> {
      if (origW <= 0 || origH <= 0 || maxLongEdge <= 0) return Pair(origW, origH)
      val longSide = maxOf(origW, origH)
      if (longSide <= maxLongEdge) return Pair(origW, origH)
      val scale = maxLongEdge.toDouble() / longSide
      val dw = maxOf(1, Math.round(origW * scale).toInt())
      val dh = maxOf(1, Math.round(origH * scale).toInt())
      return Pair(dw, dh)
    }

    /**
     * T56 S4: page-to-decode scale factors — orig/decoded per axis.
     * Production scales from the ACTUAL decoded bitmap size (density
     * rounding), never from [downscaledSize], so the mapping stays exact
     * even when the decoder rounds by a px. Pure; never throws (bad
     * decoded size yields the identity scale).
     */
    fun decodeScales(origW: Int, origH: Int, decodedW: Int, decodedH: Int): Pair<Double, Double> {
      if (decodedW <= 0 || decodedH <= 0) return Pair(1.0, 1.0)
      return Pair(origW.toDouble() / decodedW, origH.toDouble() / decodedH)
    }

    /**
     * T56 S4: maps one TL,TR,BR,BL box (8 numbers) from decode space back
     * to original page coordinates — x by [scaleX], y by [scaleY]. Pure;
     * never throws (a malformed box passes through unchanged).
     */
    fun mapBoxToOriginal(box: FloatArray, scaleX: Double, scaleY: Double): FloatArray {
      if (box.size != 8) return box.copyOf()
      return try {
        FloatArray(8) { i ->
          if (i % 2 == 0) (box[i] * scaleX).toFloat() else (box[i] * scaleY).toFloat()
        }
      } catch (_: Throwable) {
        box.copyOf()
      }
    }

    /**
     * T52 S4: capped boxes plus whether the cap dropped anything.
     * [truncated] is true only when boxes were actually removed, so
     * the caller can mark the partial [Result] (the UI partial note
     * reads "too much text or took too long"). Pure; never throws.
     */
    data class CappedBoxes(val boxes: List<Quad>, val truncated: Boolean)

    /**
     * T52 S4: keeps at most [maxBoxes] quads and reports whether the
     * cap dropped boxes — detector score first, ties by
     * bounding-box area ([quadArea]), then reading order restored
     * ([sortReadingOrder]). Below one box still keeps the single best
     * box (the cap is a safety bound, never a filter). Pure; never
     * throws.
     */
    fun capBoxesWithTruncation(quads: List<Quad>, maxBoxes: Int = MAX_BOXES_PER_PAGE): CappedBoxes {
      val n = maxOf(1, maxBoxes)
      if (quads.size <= n) return CappedBoxes(sortReadingOrder(quads), false)
      return CappedBoxes(
        sortReadingOrder(
          quads.sortedWith(compareByDescending<Quad> { it.score }.thenByDescending { quadArea(it) }).take(n)
        ),
        true
      )
    }

    /**
     * T52 S4: keeps at most [maxBoxes] quads — detector score first,
     * ties by bounding-box area ([quadArea]) — then restores reading
     * order ([sortReadingOrder]). Below one box still keeps the single
     * best box (the cap is a safety bound, never a filter). Pure;
     * never throws.
     */
    fun capBoxes(quads: List<Quad>, maxBoxes: Int = MAX_BOXES_PER_PAGE): List<Quad> =
      capBoxesWithTruncation(quads, maxBoxes).boxes

    /** Bounding-box area of a detection quad (tie-break for [capBoxes]). */
    fun quadArea(q: Quad): Double =
      (q.xs.max() - q.xs.min()) * (q.ys.max() - q.ys.min())

    /**
     * T52 S4: runs [batches] in order through [runBatch], stopping
     * before the batch that would start past the [budgetMs]
     * wall-clock budget measured from [t0Nanos] with [nanoTime].
     * Returns the collected outputs plus whether the run truncated
     * early, or null when [runBatch] aborts the run (returns null —
     * e.g. an inference error, which the caller fails like before).
     * Pure except for [runBatch]/[nanoTime]; never throws.
     */
    fun <B, R> runWithBudget(
      batches: List<B>,
      t0Nanos: Long,
      budgetMs: Long,
      nanoTime: () -> Long,
      runBatch: (B) -> R?
    ): Pair<List<R>, Boolean>? {
      val out = mutableListOf<R>()
      val budgetNanos = budgetMs * 1_000_000L
      for (b in batches) {
        if (nanoTime() - t0Nanos > budgetNanos) return Pair(out, true)
        out.add(runBatch(b) ?: return null)
      }
      return Pair(out, false)
    }

    /** One CTC hypothesis with its PaddleOCR-style recognition confidence. */
    data class CtcHyp(val text: String, val spaces: Int, val confidence: Float)

    /** One decoded rec row: reading-order index, text, confidence. */
    data class DecodedRow(val index: Int, val text: String, val confidence: Float)

    /**
     * T47 S4: max lines per rec inference. Desktop T47 measurement on
     * the 3 XFUND parity pages (2 and 4 threads, N in 4/6/8/16): no N
     * beats one-line-per-inference reliably there — the width spread
     * (40-1984 px) makes pad-to-max waste dominate and the model scales
     * its batch dim poorly below ~8 threads. 8 is PaddleOCR's
     * neighbourhood (`rec_batch_num` defaults to 6) inside the 6-16
     * window the task names. The batch INPUT peaks at
     * 8*3*48*[REC_MAX_W] floats (~18 MB worst case; ~8 MB on the parity
     * pages); the batch OUTPUT is bounded separately by
     * [REC_BATCH_PIXEL_BUDGET] (~73 MB worst case). The S22 (target,
     * L97: 40-44 lines at 0.26-0.38 s/line) decides whether batching
     * pays there; 1 restores the old path.
     */
    const val REC_BATCH_SIZE = 8

    /**
     * T47 S4: engine ids that may run with more intra-op threads (see
     * [OnnxEngine.intraOpThreadsFor]). The base ids are the catalog ids
     * ([NeuralSettings.OCR_MODEL_ID] and [NeuralSettings.OCR_FAST_MODEL_ID]);
     * the det/rec nets run under the derived ids. Anything else keeps
     * the default 2 threads.
     *
     * T50 S4: both OCR families share the thread budget. The det/rec
     * sessions stay distinct per model (`ocr-det` vs `ocr-fast-det`)
     * so the two models never evict each other; see [engineIdFor].
     */
    fun isOcrEngineId(engineId: String, baseModelId: String = NeuralSettings.OCR_MODEL_ID): Boolean {
      if (engineId == baseModelId || engineId == detEngineId(baseModelId) || engineId == recEngineId(baseModelId)) {
        return true
      }
      val fast = NeuralSettings.OCR_FAST_MODEL_ID
      return engineId == fast || engineId == detEngineId(fast) || engineId == recEngineId(fast)
    }

    /**
     * One rec batch: [order] maps batch positions back to the reading
     * order, [width] is the batch max width (stride-8, padded with the
     * single-line pad value by [stackRecBatch]).
     */
    data class RecBatch(val order: List<Int>, val width: Int)

    /**
     * T47 S4: memory bound for one batch: lines x batch-max-width in
     * columns. The rec head emits ~18710 floats per step with one step
     * per 8 columns, so the batch output holds about `n x Wmax / 8 x
     * 18710` floats: 8192 columns bound it to ~19M floats (~73MB)
     * worst case (two full-[REC_MAX_W] lines), ~36MB on the widest
     * parity batch, instead of ~293MB for an unbounded batch of 8
     * full-width lines. Batches of 8 lines up to 1024 wide — most lines
     * on the parity pages (median <= 792) — stay whole. T48 S4: the
     * output now stays in the ORT native buffer (decoded in place,
     * never copied to the Java heap), so this bound sizes native
     * memory only.
     */
    const val REC_BATCH_PIXEL_BUDGET = 8192

    /**
     * T47 S4: groups line indexes into batches of up to [batchSize],
     * sorted by line width — at the fixed [REC_H] the width IS the
     * aspect ratio, PaddleOCR TextRecognizer-style — so each batch pads
     * to the smallest possible max width. A batch also closes before
     * `size x nextWidth` would pass [pixelBudget] (widths sort
     * ascending, so the next width bounds the new max): wide lines
     * travel in smaller batches instead of blowing the output tensor.
     * Never throws (a non-positive [batchSize] behaves as 1; one line
     * wider than the budget still runs alone).
     */
    fun buildRecBatches(
      widths: List<Int>,
      batchSize: Int = REC_BATCH_SIZE,
      pixelBudget: Int = REC_BATCH_PIXEL_BUDGET
    ): List<RecBatch> {
      val n = maxOf(1, batchSize)
      val budget = maxOf(1, pixelBudget)
      if (widths.isEmpty()) return emptyList()
      val out = mutableListOf<RecBatch>()
      var cur = mutableListOf<Int>()
      for (idx in widths.indices.sortedBy { widths[it] }) {
        val w = widths[idx]
        if (cur.isNotEmpty() && (cur.size >= n || (cur.size + 1) * w > budget)) {
          out.add(RecBatch(cur, strideCeil(cur.maxOf { widths[it] })))
          cur = mutableListOf()
        }
        cur.add(idx)
      }
      if (cur.isNotEmpty()) out.add(RecBatch(cur, strideCeil(cur.maxOf { widths[it] })))
      return out
    }

    private fun strideCeil(w: Int): Int = ((w + REC_STRIDE - 1) / REC_STRIDE) * REC_STRIDE

    /**
     * T47 S4: stacks one batch's preprocessed rows
     * ([recPreprocess] output, stride-8 padded) into a single
     * `[n,3,48,width]` tensor, extending each row to [width] with the
     * exact single-line pad value (white = 1.0 after /127.5-1). Never
     * throws (short rows pad, missing cells stay 1.0).
     */
    fun stackRecBatch(rows: List<Pair<FloatArray, Int>>, width: Int): FloatArray {
      val plane = REC_H * width
      val out = FloatArray(rows.size * 3 * plane) { 1.0f }
      rows.forEachIndexed { r, (data, rowW) ->
        val copyW = minOf(rowW, width)
        for (c in 0 until 3) {
          val srcPlane = REC_H * rowW
          for (y in 0 until REC_H) {
            val srcBase = c * srcPlane + y * rowW
            val dstBase = (r * 3 + c) * plane + y * width
            for (x in 0 until copyW) {
              val v = data.getOrNull(srcBase + x) ?: 1.0f
              out[dstBase + x] = v
            }
          }
        }
      }
      return out
    }

    /**
     * T47 S4: the exact scaled width [recPreprocess] produces for a
     * [w]x[h] crop, without pixels — the batching sort needs widths
     * before preprocessing. Single source for both (recPreprocess
     * delegates here), so they cannot drift.
     */
    fun recScaledWidth(w: Int, h: Int): Int {
      val scale = REC_H.toDouble() / maxOf(1, h)
      val scaledW = minOf(maxOf(REC_MIN_W, Math.round(w * scale).toInt()), REC_MAX_W)
      return ((scaledW + REC_STRIDE - 1) / REC_STRIDE) * REC_STRIDE
    }

    /**
     * Item 1 S4: distinct engine session ids for the two OCR nets.
     * `OnnxEngine.infer` evicts every OTHER cached session registered
     * under the same id whenever it loads a new file, so running det
     * and rec under the bare model id re-hashed ~21 MB and recreated
     * both sessions on EVERY page. The nets now cache independently
     * (`"<modelId>-det"`, `"<modelId>-rec"`) and every release site
     * drops both ([releaseSessions]).
     */
    fun detEngineId(modelId: String): String = "$modelId-det"
    fun recEngineId(modelId: String): String = "$modelId-rec"

    /**
     * Engine id for one catalog file: the det/rec net ids for the
     * weight files of either OCR model, the bare model id for anything
     * else (the yml dicts never run; other models have a single net).
     *
     * T50 S4: the fast rec weights map to the fast rec session id, so
     * `ocr-rec` and `ocr-fast-rec` cache independently and neither
     * evicts the other; the two dict names both map to the bare id.
     */
    fun engineIdFor(modelId: String, fileName: String): String = when (fileName) {
      DET_FILE_NAME -> detEngineId(modelId)
      REC_FILE_NAME, FAST_REC_FILE_NAME -> recEngineId(modelId)
      else -> modelId
    }

    /**
     * T50 S4: rec/dict file names for one OCR model id (`ocr-fast`
     * uses the tiny rec weights with their own dictionary; every other
     * id — including `ocr` and unknown ids, which resolve to `ocr`
     * upstream — uses the small rec pair). Pure, JVM-tested; the only
     * place that maps model -> file roles, so the command and the tests
     * share it.
     */
    fun recFileNameFor(modelId: String): String =
      if (modelId == NeuralSettings.OCR_FAST_MODEL_ID) FAST_REC_FILE_NAME else REC_FILE_NAME

    /** T50 S4: dict file name for one OCR model id (see [recFileNameFor]). */
    fun dictFileNameFor(modelId: String): String =
      if (modelId == NeuralSettings.OCR_FAST_MODEL_ID) FAST_DICT_FILE_NAME else DICT_FILE_NAME

    /**
     * Releases both OCR sessions cached under the derived ids. Every
     * site that releases `modelId` must call this too (idle release,
     * version cleanup, delete): releasing only the bare id would leak
     * both nets. Never throws.
     */
    fun releaseSessions(modelId: String) {
      try {
        OnnxEngine.release(detEngineId(modelId))
      } catch (_: Throwable) {
      }
      try {
        OnnxEngine.release(recEngineId(modelId))
      } catch (_: Throwable) {
      }
    }

    /**
     * Provenance digest for the command receipt: both weights that ran,
     * in det+rec order.
     */
    fun combinedSha256(detSha256: String, recSha256: String): String =
      "$detSha256+$recSha256"

    /**
     * Parses the rec `character_dict` out of the pinned `inference.yml`
     * (returns `[""] + dict`, mirroring `load_vocab`). The file is
     * pinned by sha256 in the catalog, so its layout is frozen; still,
     * anything unexpected yields null instead of a guessed dict. Never
     * throws.
     */
    fun loadVocab(yml: File): List<String>? {
      return try {
        val lines = yml.readLines()
        val head = lines.indexOfFirst { it.matches(Regex("^\\s*character_dict:\\s*$")) }
        if (head < 0) return null
        // Entries keep the key's own indent in the pinned file
        // ("  character_dict:" then "  - '...'"), so the block is
        // every following indented `- ` line up to the first
        // non-blank line that is not one (a sibling key or EOF).
        val entry = Regex("^\\s+-\\s(.*)$")
        val dict = mutableListOf<String>()
        for (i in head + 1 until lines.size) {
          val line = lines[i]
          if (line.isBlank()) continue
          val m = entry.matchEntire(line) ?: break
          dict.add(unquoteYaml(m.groupValues[1].trimEnd()))
        }
        if (dict.isEmpty()) return null
        listOf("") + dict
      } catch (_: Throwable) {
        null
      }
    }

    private fun unquoteYaml(raw: String): String {
      if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
        return raw.substring(1, raw.length - 1).replace("''", "'")
      }
      if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
        val body = raw.substring(1, raw.length - 1)
        val sb = StringBuilder()
        var i = 0
        while (i < body.length) {
          val c = body[i]
          if (c == '\\' && i + 1 < body.length) {
            when (body[i + 1]) {
              '"' -> sb.append('"')
              '\\' -> sb.append('\\')
              '/' -> sb.append('/')
              'b' -> sb.append('\b')
              'f' -> sb.append('\u000C')
              'n' -> sb.append('\n')
              'r' -> sb.append('\r')
              't' -> sb.append('\t')
              'u' -> {
                if (i + 5 < body.length) {
                  sb.append(body.substring(i + 2, i + 6).toInt(16).toChar())
                  i += 4
                } else {
                  sb.append(c)
                  sb.append(body[i + 1])
                }
              }
              else -> {
                sb.append(c)
                sb.append(body[i + 1])
              }
            }
            i += 2
          } else {
            sb.append(c)
            i++
          }
        }
        return sb.toString()
      }
      return raw
    }

    /**
     * Letterbox geometry (mirrors `letterbox`): scale capped so the
     * long side fits [maxSide] (snapped down to the stride grid),
     * canvas dims snapped UP to a stride multiple, fractional pads.
     */
    fun letterboxOf(srcW: Int, srcH: Int, maxSide: Int = DET_MAX_SIDE): Letterbox {
      require(srcW > 0 && srcH > 0) { "bad image $srcW x $srcH" }
      val maxSideN = maxOf(DET_STRIDE, (maxSide / DET_STRIDE) * DET_STRIDE)
      val longSide = maxOf(srcW, srcH)
      val scale = minOf(1.0, maxSideN.toDouble() / longSide)
      val dstW = ceil(maxOf(DET_STRIDE, Math.round(srcW * scale).toInt()) / DET_STRIDE.toDouble()).toInt() * DET_STRIDE
      val dstH = ceil(maxOf(DET_STRIDE, Math.round(srcH * scale).toInt()) / DET_STRIDE.toDouble()).toInt() * DET_STRIDE
      return Letterbox(scale, (dstW - srcW * scale) / 2.0, (dstH - srcH * scale) / 2.0, dstW, dstH)
    }

    /**
     * `det_preprocess`: ARGB -> RGB small side on a black canvas +
     * ImageNet normalize, CHW float32 (the batch dim travels in the
     * tensor shape, like the Python port).
     */
    fun detPreprocess(argb: IntArray, w: Int, h: Int): Pair<FloatArray, Letterbox> {
      require(w > 0 && h > 0 && argb.size >= w * h) { "bad image $w x $h" }
      val lb = letterboxOf(w, h)
      val sw = maxOf(1, Math.round(w * lb.scale).toInt())
      val sh = maxOf(1, Math.round(h * lb.scale).toInt())
      val small = UvDocDewarper.downscaleBilinear(argb, w, h, sw, sh)
      val x0 = Math.round(lb.padX).toInt()
      val y0 = Math.round(lb.padY).toInt()
      val out = FloatArray(3 * lb.dstW * lb.dstH)
      val plane = lb.dstW * lb.dstH
      // The whole canvas — padding bars included — is normalized like
      // the Python port (black 0.0 input, not zero output).
      for (i in 0 until plane) {
        out[i] = (0f - DET_MEAN[0]) / DET_STD[0]
        out[plane + i] = (0f - DET_MEAN[1]) / DET_STD[1]
        out[2 * plane + i] = (0f - DET_MEAN[2]) / DET_STD[2]
      }
      for (y in 0 until sh) {
        for (x in 0 until sw) {
          val px = small[y * sw + x]
          val dst = (y0 + y) * lb.dstW + (x0 + x)
          val r = ((px shr 16) and 0xFF) / 255.0f
          val g = ((px shr 8) and 0xFF) / 255.0f
          val b = (px and 0xFF) / 255.0f
          out[dst] = (r - DET_MEAN[0]) / DET_STD[0]
          out[plane + dst] = (g - DET_MEAN[1]) / DET_STD[1]
          out[2 * plane + dst] = (b - DET_MEAN[2]) / DET_STD[2]
        }
      }
      return Pair(out, lb)
    }

    /**
     * DB post-process over the stride-1 probability map (mirrors
     * `db_postprocess`: 4-neighbourhood flood fill, box_thresh +
     * area + side floors, oriented unclip for tilted components, axis
     * unclip otherwise, score-descending, top [MAX_CANDIDATES]).
     */
    fun dbPostprocess(prob: FloatArray, w: Int, h: Int): List<Quad> {
      require(prob.size == w * h) { "bad map ${prob.size} for $w x $h" }
      val binary = BooleanArray(w * h) { prob[it] >= DB_THRESH }
      val visited = BooleanArray(w * h)
      val out = mutableListOf<Quad>()
      val queue = ArrayDeque<Int>()
      for (y in 0 until h) {
        for (x in 0 until w) {
          val start = y * w + x
          if (!binary[start] || visited[start]) continue
          queue.clear()
          queue.add(start)
          visited[start] = true
          val xs = mutableListOf<Int>()
          val ys = mutableListOf<Int>()
          var sum = 0.0
          while (queue.isNotEmpty()) {
            val c = queue.removeFirst()
            val cx = c % w
            val cy = c / w
            xs.add(cx)
            ys.add(cy)
            sum += prob[c]
            if (cx + 1 < w && binary[c + 1] && !visited[c + 1]) {
              visited[c + 1] = true
              queue.add(c + 1)
            }
            if (cx - 1 >= 0 && binary[c - 1] && !visited[c - 1]) {
              visited[c - 1] = true
              queue.add(c - 1)
            }
            if (cy + 1 < h && binary[c + w] && !visited[c + w]) {
              visited[c + w] = true
              queue.add(c + w)
            }
            if (cy - 1 >= 0 && binary[c - w] && !visited[c - w]) {
              visited[c - w] = true
              queue.add(c - w)
            }
          }
          val count = xs.size
          if (count == 0) continue
          val mean = (sum / count).toFloat()
          if (mean < BOX_THRESH || count < MIN_AREA) continue
          var mnx = xs[0]
          var mxx = xs[0]
          var mny = ys[0]
          var mxy = ys[0]
          for (i in 1 until count) {
            if (xs[i] < mnx) mnx = xs[i]
            if (xs[i] > mxx) mxx = xs[i]
            if (ys[i] < mny) mny = ys[i]
            if (ys[i] > mxy) mxy = ys[i]
          }
          if (mxx - mnx + 1 < MIN_SIDE || mxy - mny + 1 < MIN_SIDE) continue
          val rowSpans = HashMap<Int, IntArray>()
          val colSpans = HashMap<Int, IntArray>()
          for (i in 0 until count) {
            val cx = xs[i]
            val cy = ys[i]
            val r = rowSpans[cy]
            if (r == null) rowSpans[cy] = intArrayOf(cx, cx)
            else {
              if (cx < r[0]) r[0] = cx
              if (cx > r[1]) r[1] = cx
            }
            val c = colSpans[cx]
            if (c == null) colSpans[cx] = intArrayOf(cy, cy)
            else {
              if (cy < c[0]) c[0] = cy
              if (cy > c[1]) c[1] = cy
            }
          }
          val bw = mxx - mnx + 1
          val bh = mxy - mny + 1
          var quad: Quad? = null
          if (bw >= bh) {
            quad = orientedUnclip(xs.toIntArray(), ys.toIntArray(), count, mean)
          }
          if (quad == null) {
            quad = axisUnclip(bw, bh, mnx, mxx, mny, mxy, rowSpans, colSpans, mean)
          }
          out.add(quad)
        }
      }
      out.sortByDescending { it.score }
      return if (out.size > MAX_CANDIDATES) out.subList(0, MAX_CANDIDATES) else out
    }

    private fun spanPercentile(spans: Map<Int, IntArray>): Double {
      val vals = spans.values.map { (it[1] - it[0] + 1).toDouble() }.sorted()
      return vals[minOf(vals.size - 1, floor(THICKNESS_PERCENTILE * (vals.size - 1)).toInt())]
    }

    private fun axisUnclip(
      bw: Int,
      bh: Int,
      mnx: Int,
      mxx: Int,
      mny: Int,
      mxy: Int,
      rowSpans: Map<Int, IntArray>,
      colSpans: Map<Int, IntArray>,
      mean: Float
    ): Quad {
      val horizontal = bw >= bh
      val length = maxOf(1.0, (if (horizontal) bw else bh).toDouble())
      val thickness = maxOf(1.0, spanPercentile(if (horizontal) colSpans else rowSpans))
      val d = length * thickness * maxOf(0.0, UNCLIP_RATIO.toDouble()) / (2.0 * (length + thickness))
      return Quad(
        doubleArrayOf(mnx - d, mxx + 1 + d, mxx + 1 + d, mnx - d),
        doubleArrayOf(mny - d, mny - d, mxy + 1 + d, mxy + 1 + d),
        mean
      )
    }

    private fun orientedUnclip(px: IntArray, py: IntArray, count: Int, mean: Float): Quad? {
      var mx = 0.0
      var my = 0.0
      for (i in 0 until count) {
        mx += px[i]
        my += py[i]
      }
      mx /= count
      my /= count
      var num = 0.0
      var den = 0.0
      for (i in 0 until count) {
        val dx = px[i] - mx
        val dy = py[i] - my
        num += 2.0 * dx * dy
        den += dx * dx - dy * dy
      }
      val deg = abs(Math.toDegrees(0.5 * atan2(num, den)))
      if (deg < MIN_TILT_DEG || deg > MAX_TILT_DEG) return null
      val angle = 0.5 * atan2(num, den)
      val ux = cos(angle)
      val uy = sin(angle)
      val vx = -sin(angle)
      val vy = cos(angle)
      val u = DoubleArray(count) { i -> (px[i] + 0.5) * ux + (py[i] + 0.5) * uy }
      val v = DoubleArray(count) { i -> (px[i] + 0.5) * vx + (py[i] + 0.5) * vy }
      var uMin = u[0]
      var uMax = u[0]
      var vMin = v[0]
      var vMax = v[0]
      for (i in 1 until count) {
        if (u[i] < uMin) uMin = u[i]
        if (u[i] > uMax) uMax = u[i]
        if (v[i] < vMin) vMin = v[i]
        if (v[i] > vMax) vMax = v[i]
      }
      val cells = maxOf(1, floor(uMax - uMin).toInt() + 1)
      val lo = DoubleArray(cells) { Double.POSITIVE_INFINITY }
      val hi = DoubleArray(cells) { Double.NEGATIVE_INFINITY }
      for (i in 0 until count) {
        val cell = ((px[i] + 0.5) * ux + (py[i] + 0.5) * uy - uMin + 1e-9).toInt()
          .coerceIn(0, cells - 1)
        if (v[i] < lo[cell]) lo[cell] = v[i]
        if (v[i] > hi[cell]) hi[cell] = v[i]
      }
      val spans = (0 until cells)
        .filter { lo[it] != Double.POSITIVE_INFINITY }
        .map { hi[it] - lo[it] + 1.0 }
        .sorted()
      if (spans.isEmpty()) return null
      val thickness = maxOf(1.0, spans[minOf(spans.size - 1, floor(THICKNESS_PERCENTILE * (spans.size - 1)).toInt())])
      val length = maxOf(1.0, uMax - uMin + 1.0)
      if (length / thickness < MIN_ELONGATION) return null
      val d = length * thickness * maxOf(0.0, UNCLIP_RATIO.toDouble()) / (2.0 * (length + thickness))
      val u0 = uMin - 0.5 - d
      val u1 = uMax + 0.5 + d
      val v0 = vMin - 0.5 - d
      val v1 = vMax + 0.5 + d
      return Quad(
        doubleArrayOf(u0 * ux + v0 * vx, u1 * ux + v0 * vx, u1 * ux + v1 * vx, u0 * ux + v1 * vx),
        doubleArrayOf(u0 * uy + v0 * vy, u1 * uy + v0 * vy, u1 * uy + v1 * vy, u0 * uy + v1 * vy),
        mean
      )
    }

    /**
     * Reading order (mirrors `page_predict`): top edge first, then the
     * left edge.
     */
    fun sortReadingOrder(quads: List<Quad>): List<Quad> =
      quads.sortedWith(compareBy({ it.ys.min() }, { it.xs.min() }))

    /**
     * Perspective warp of one page-space quad (mirrors `quad_crop`:
     * destination rect from the top/left edge lengths, bilinear
     * sampling, white outside the photo). Falls back to the
     * axis-aligned bounding box when the quad is degenerate. Never
     * throws (empty crop on failure; the caller skips it).
     */
    fun quadCrop(src: IntArray, w: Int, h: Int, q: Quad): Crop {
      return try {
        if (w <= 0 || h <= 0 || src.size < w * h) return Crop(IntArray(0), 0, 0)
        val srcW = maxOf(1, Math.round(sqrt((q.xs[1] - q.xs[0]) * (q.xs[1] - q.xs[0]) + (q.ys[1] - q.ys[0]) * (q.ys[1] - q.ys[0]))).toInt())
        val srcH = maxOf(1, Math.round(sqrt((q.xs[3] - q.xs[0]) * (q.xs[3] - q.xs[0]) + (q.ys[3] - q.ys[0]) * (q.ys[3] - q.ys[0]))).toInt())
        val m = findHomography(
          doubleArrayOf(q.xs[0], q.ys[0], q.xs[1], q.ys[1], q.xs[2], q.ys[2], q.xs[3], q.ys[3]),
          doubleArrayOf(0.0, 0.0, srcW.toDouble(), 0.0, srcW.toDouble(), srcH.toDouble(), 0.0, srcH.toDouble())
        )
        if (m == null) {
          val x0 = floor(q.xs.min()).toInt().coerceIn(0, w)
          val x1 = ceil(q.xs.max()).toInt().coerceIn(0, w)
          val y0 = floor(q.ys.min()).toInt().coerceIn(0, h)
          val y1 = ceil(q.ys.max()).toInt().coerceIn(0, h)
          if (x1 <= x0 || y1 <= y0) return Crop(IntArray(0), 0, 0)
          val cw = x1 - x0
          val ch = y1 - y0
          val out = IntArray(cw * ch)
          for (y in 0 until ch) src.copyInto(out, y * cw, (y0 + y) * w + x0, (y0 + y) * w + x0 + cw)
          return Crop(out, cw, ch)
        }
        val inv = invert33(m) ?: return Crop(IntArray(0), 0, 0)
        val out = IntArray(srcW * srcH)
        for (y in 0 until srcH) {
          for (x in 0 until srcW) {
            val sx = inv[0] * x + inv[1] * y + inv[2]
            val sy = inv[3] * x + inv[4] * y + inv[5]
            val sz = inv[6] * x + inv[7] * y + inv[8]
            if (abs(sz) < 1e-12) {
              out[y * srcW + x] = -1
            } else {
              out[y * srcW + x] = sampleBilinearWhite(src, w, h, sx / sz, sy / sz)
            }
          }
        }
        Crop(out, srcW, srcH)
      } catch (_: Throwable) {
        Crop(IntArray(0), 0, 0)
      }
    }

    private fun findHomography(src: DoubleArray, dst: DoubleArray): DoubleArray? {
      val a = Array(8) { DoubleArray(9) }
      for (i in 0 until 4) {
        val x = src[2 * i]
        val y = src[2 * i + 1]
        val u = dst[2 * i]
        val v = dst[2 * i + 1]
        a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
        a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
      }
      for (col in 0 until 8) {
        var piv = col
        for (row in col + 1 until 8) {
          if (abs(a[row][col]) > abs(a[piv][col])) piv = row
        }
        if (abs(a[piv][col]) < 1e-12) return null
        if (piv != col) {
          val tmp = a[col]
          a[col] = a[piv]
          a[piv] = tmp
        }
        val div = a[col][col]
        for (k in col until 9) a[col][k] /= div
        for (row in 0 until 8) {
          if (row == col) continue
          val f = a[row][col]
          if (f != 0.0) {
            for (k in col until 9) a[row][k] -= f * a[col][k]
          }
        }
      }
      return DoubleArray(9) { i -> if (i < 8) a[i][8] else 1.0 }
    }

    private fun invert33(m: DoubleArray): DoubleArray? {
      val det = m[0] * (m[4] * m[8] - m[5] * m[7]) -
        m[1] * (m[3] * m[8] - m[5] * m[6]) +
        m[2] * (m[3] * m[7] - m[4] * m[6])
      if (abs(det) < 1e-18) return null
      return doubleArrayOf(
        (m[4] * m[8] - m[5] * m[7]) / det,
        (m[2] * m[7] - m[1] * m[8]) / det,
        (m[1] * m[5] - m[2] * m[4]) / det,
        (m[5] * m[6] - m[3] * m[8]) / det,
        (m[0] * m[8] - m[2] * m[6]) / det,
        (m[2] * m[3] - m[0] * m[5]) / det,
        (m[3] * m[7] - m[4] * m[6]) / det,
        (m[1] * m[6] - m[0] * m[7]) / det,
        (m[0] * m[4] - m[1] * m[3]) / det
      )
    }

    private fun sampleBilinearWhite(src: IntArray, w: Int, h: Int, fx: Double, fy: Double): Int {
      // Out-of-range taps read white (cv2 BORDER_CONSTANT 255).
      fun channel(x: Int, y: Int, s: Int): Double {
        if (x < 0 || y < 0 || x >= w || y >= h) return 255.0
        return (((src[y * w + x] shr s) and 0xFF).toDouble())
      }
      val x0 = floor(fx).toInt()
      val y0 = floor(fy).toInt()
      val wx = (fx - x0).coerceIn(0.0, 1.0)
      val wy = (fy - y0).coerceIn(0.0, 1.0)
      val w00 = (1 - wx) * (1 - wy)
      val w10 = wx * (1 - wy)
      val w01 = (1 - wx) * wy
      val w11 = wx * wy
      val r = w00 * channel(x0, y0, 16) + w10 * channel(x0 + 1, y0, 16) +
        w01 * channel(x0, y0 + 1, 16) + w11 * channel(x0 + 1, y0 + 1, 16)
      val g = w00 * channel(x0, y0, 8) + w10 * channel(x0 + 1, y0, 8) +
        w01 * channel(x0, y0 + 1, 8) + w11 * channel(x0 + 1, y0 + 1, 8)
      val b = w00 * channel(x0, y0, 0) + w10 * channel(x0 + 1, y0, 0) +
        w01 * channel(x0, y0 + 1, 0) + w11 * channel(x0 + 1, y0 + 1, 0)
      return (0xFF shl 24) or
        (r.toInt().coerceIn(0, 255) shl 16) or
        (g.toInt().coerceIn(0, 255) shl 8) or
        b.toInt().coerceIn(0, 255)
    }

    /**
     * `rec_preprocess`: scale to height [REC_H] (mipmap-halving first,
     * like the production path), width padded UP to [REC_STRIDE] with
     * white, RGB /127.5-1, NCHW. Widths past [REC_MAX_W] clamp (item 2:
     * height stays 48 like upstream `RecResizeImg`, only the width
     * clamps). Returns the input and the padded width (the tensor shape).
     */
    fun recPreprocess(argb: IntArray, w: Int, h: Int): Pair<FloatArray, Int> {
      require(w > 0 && h > 0 && argb.size >= w * h) { "bad crop $w x $h" }
      val scaledW = recScaledWidth(w, h)
      var img = argb
      var iw = w
      var ih = h
      while (ih > 2 * REC_H && iw >= 2) {
        val dw = maxOf(1, iw / 2)
        val dh = maxOf(1, ih / 2)
        img = UvDocDewarper.downscaleBilinear(img, iw, ih, dw, dh)
        iw = dw
        ih = dh
      }
      val small = UvDocDewarper.downscaleBilinear(img, iw, ih, scaledW, REC_H)
      val paddedW = ((scaledW + REC_STRIDE - 1) / REC_STRIDE) * REC_STRIDE
      val out = FloatArray(3 * REC_H * paddedW) { 1.0f }
      val plane = REC_H * paddedW
      for (y in 0 until REC_H) {
        for (x in 0 until scaledW) {
          val px = small[y * scaledW + x]
          val o = y * paddedW + x
          out[o] = (((px shr 16) and 0xFF) / 127.5f - 1.0f)
          out[plane + o] = (((px shr 8) and 0xFF) / 127.5f - 1.0f)
          out[2 * plane + o] = ((px and 0xFF) / 127.5f - 1.0f)
        }
      }
      return Pair(out, paddedW)
    }

    /**
     * T52 S4/S8: greedy CTC decode of one row read in place from the
     * ORT output buffer (absolute reads from [base], no copy), with
     * the PaddleOCR-style recognition confidence (see [ctcHypInPlace]).
     * Same argmax/blank-collapse/trailing-space rule as [ctcDecode]:
     * blank is class 0, the trailing class (index `vocab.size`) is a
     * regular token decoded as a space, repeats collapse, and a
     * repeated char after a space IS emitted. Never throws (bad
     * bounds yield an empty decode).
     */
    fun ctcDecodeInPlace(
      buffer: FloatBuffer,
      base: Int,
      steps: Int,
      vocab: List<String>
    ): Pair<String, Int> {
      val hyp = ctcHypInPlace(buffer, base, steps, vocab)
      return Pair(hyp.text, hyp.spaces)
    }

    /**
     * T52 S4: in-place CTC decode with confidence, single pass over
     * the ORT native buffer — the confidence is computed from the
     * same absolute reads as the argmax, with no heap copy (T48
     * constraint: the batch output must never be copied to Java).
     * `confidence` is the mean of the per-step max softmax/probability
     * over non-blank CTC steps (blank is class 0; the trailing space
     * class counts as non-blank; repeats count per step, collapsed or
     * not) — the value PaddleOCR's TextRecognizer averages for
     * `drop_score`. The v6 rec heads emit softmax probabilities (rows
     * sum to 1, verified on XFUND), so the max probability is the row
     * max directly; a head emitting raw logits is soft-maxes first —
     * the per-batch mode probe in [decodeRecRows] picks the branch
     * from the first row. 0.0 when no step decodes non-blank. Never
     * throws (bad bounds yield an empty decode).
     */
    fun ctcHypInPlace(
      buffer: FloatBuffer,
      base: Int,
      steps: Int,
      vocab: List<String>,
      probMode: Boolean = true
    ): CtcHyp {
      return try {
        val nCls = vocab.size + 1
        if (vocab.isEmpty() || steps < 1 || base < 0) return CtcHyp("", 0, 0.0f)
        if (base.toLong() + steps.toLong() * nCls > buffer.capacity().toLong()) return CtcHyp("", 0, 0.0f)
        val sb = StringBuilder()
        var spaces = 0
        var prev = -1
        var confSum = 0.0
        var confCount = 0
        for (t in 0 until steps) {
          val rowBase = base + t * nCls
          var am = 0
          var best = buffer.get(rowBase)
          for (c in 1 until nCls) {
            val v = buffer.get(rowBase + c)
            if (v > best) {
              best = v
              am = c
            }
          }
          if (am != 0) {
            val prob = if (probMode) {
              best.toDouble()
            } else {
              var sum = 0.0
              for (c in 0 until nCls) {
                sum += exp((buffer.get(rowBase + c) - best).toDouble())
              }
              1.0 / sum
            }
            confSum += prob
            confCount++
          }
          if (am == nCls - 1) {
            am = -2
            spaces++
          }
          val tok = if (am == -2) " " else if (am == 0) "" else vocab[am]
          if (tok != "" && am != prev) sb.append(tok)
          prev = am
        }
        val conf = if (confCount > 0) (confSum / confCount).toFloat() else 0.0f
        CtcHyp(sb.toString(), spaces, conf)
      } catch (_: Throwable) {
        CtcHyp("", 0, 0.0f)
      }
    }

    /**
     * T48 S4: decodes one rec batch in place from the ORT output
     * tensor (see [OnnxEngine.inferWithFirstOutput]): validates the
     * `[n,steps,nCls]` shape against the batch ([n] rows,
     * `nCls = vocab.size + 1`) and the buffer capacity, probes the
     * first row for the probability/logit mode (see [ctcHypInPlace]),
     * then runs [ctcHypInPlace] per batch position. Returns the
     * reading-order index with its text and confidence per row, or
     * null on any shape mismatch (the caller treats it as a failed
     * recognition, like a bad tensor shape before). Never throws.
     */
    fun decodeRecRows(
      buffer: FloatBuffer,
      shape: LongArray,
      n: Int,
      vocab: List<String>,
      order: List<Int>
    ): List<DecodedRow>? {
      return try {
        val nCls = vocab.size + 1
        if (vocab.isEmpty() || n < 1 || order.size != n) return null
        if (shape.size != 3 || shape[0] != n.toLong() || shape[2].toInt() != nCls) return null
        val stepsL = shape[1]
        if (stepsL < 1L || stepsL > Int.MAX_VALUE) return null
        val steps = stepsL.toInt()
        if (n.toLong() * stepsL * nCls > buffer.capacity().toLong()) return null
        val probMode = isProbRow(buffer, 0, nCls)
        order.mapIndexed { row, idx ->
          val hyp = ctcHypInPlace(buffer, row * steps * nCls, steps, vocab, probMode)
          DecodedRow(idx, hyp.text, hyp.confidence)
        }
      } catch (_: Throwable) {
        null
      }
    }

    /**
     * T52 S4: probability/logit probe for [decodeRecRows] — the first
     * output row sums to 1 (within 1e-3, like the bench) with every
     * value inside [0,1] exactly when the head emits softmax
     * probabilities. One row decides the whole batch (single head).
     * Never throws (any read failure reads as logit mode).
     */
    private fun isProbRow(buffer: FloatBuffer, base: Int, nCls: Int): Boolean {
      return try {
        if (base < 0 || base.toLong() + nCls > buffer.capacity().toLong()) return false
        var sum = 0.0
        for (c in 0 until nCls) {
          val v = buffer.get(base + c).toDouble()
          if (v < 0.0 || v > 1.0) return false
          sum += v
        }
        abs(sum - 1.0) <= 1e-3
      } catch (_: Throwable) {
        false
      }
    }

    /**
     * Greedy CTC decode (mirrors `CtcDecoder`). Blank is class 0; the
     * v6 head's trailing class (index `vocab.size`, i.e. len(dict)+1)
     * is a regular token decoded as a space — repeats collapse, and a
     * repeated char after a space IS emitted. Returns the text and the
     * space-class hit count (diagnostic, like the bench's
     * `extra_class_hits`).
     */
    fun ctcDecode(logits: FloatArray, vocab: List<String>): Pair<String, Int> {
      val nCls = vocab.size + 1
      if (logits.isEmpty() || vocab.isEmpty()) return Pair("", 0)
      if (logits.size % nCls != 0) return Pair("", 0)
      val sb = StringBuilder()
      var spaces = 0
      var prev = -1
      val steps = logits.size / nCls
      for (t in 0 until steps) {
        var am = 0
        var best = logits[t * nCls]
        for (c in 1 until nCls) {
          val v = logits[t * nCls + c]
          if (v > best) {
            best = v
            am = c
          }
        }
        if (am == nCls - 1) {
          am = -2
          spaces++
        }
        val tok = if (am == -2) " " else if (am == 0) "" else vocab[am]
        if (tok != "" && am != prev) sb.append(tok)
        prev = am
      }
      return Pair(sb.toString(), spaces)
    }
  }
}
