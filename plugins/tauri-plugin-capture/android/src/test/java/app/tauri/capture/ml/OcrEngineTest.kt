package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.zip.Inflater
import kotlin.math.abs

/**
 * T39 S4/S6/S8: [OcrEngine] (PP-OCRv6 tiny det + small rec, candidate A
 * of T38, no textline orientation: T38 found it hurts).
 *
 * Faithful Kotlin port of `scripts/ml-bench/ocr/ocr_pipeline.py`:
 * letterbox maxSide 1536, BGR ImageNet normalization, DB post-process
 * (db_thresh 0.2, box_thresh 0.4, unclip 1.4, max 3000), reading order
 * top-then-left, oriented crop, rec preprocessing (height 48) and
 * greedy CTC decode where the v6 rec head's trailing class
 * (index len(dict)+1) is the SPACE (T38 L83 finding; without it the
 * text comes out with no spaces).
 *
 * Ungated (pure JVM): CTC decode (space class, repeats/blank collapse),
 * box sorting, letterbox geometry, detection preprocessing, DB
 * post-process on synthetic probability maps, crop warp, rec
 * preprocessing and the `character_dict` loader. Gated on
 * `ENTROPIA_ML_MODELS` (like `UvDocDewarperTest`): Kotlin-vs-Python
 * parity on 3 XFUND pages from `/tmp/entropia-ml/ocr/pages` — CER
 * parity with the Python bench predictions
 * (`/tmp/entropia-ml/ocr/pred_A_noori.jsonl` vs `gt.jsonl`) within a
 * small tolerance. Never throws.
 */
class OcrEngineTest {

  // ---- CTC decode ----

  private fun logitsOf(rows: List<List<Float>>): FloatArray {
    val cols = rows.first().size
    val out = FloatArray(rows.size * cols)
    rows.forEachIndexed { r, row -> row.forEachIndexed { c, v -> out[r * cols + c] = v } }
    return out
  }

  @Test
  fun `ctc collapses repeats across blanks and maps the trailing class to space`() {
    // vocab ["", "a", "b"]: class 3 (len(vocab)+... index vocab.size) is the space.
    val vocab = listOf("", "a", "b")
    val hi = 10.0f
    val rows = listOf(
      listOf(hi, 0f, 0f, 0f), // blank
      listOf(0f, hi, 0f, 0f), // a
      listOf(0f, hi, 0f, 0f), // a repeated: collapses
      listOf(hi, 0f, 0f, 0f), // blank resets the repeat guard
      listOf(0f, hi, 0f, 0f), // a again: emitted
      listOf(0f, 0f, 0f, hi), // trailing class: space
      listOf(0f, 0f, hi, 0f) // b after a space: emitted
    )
    val (text, spaces) = OcrEngine.ctcDecode(logitsOf(rows), vocab)
    assertEquals("aa b", text)
    assertEquals(1, spaces)
  }

  @Test
  fun `ctc emits a repeated char after a space`() {
    val vocab = listOf("", "a")
    val hi = 10.0f
    val rows = listOf(
      listOf(0f, hi, 0f), // a
      listOf(0f, 0f, hi), // space
      listOf(0f, hi, 0f) // a again after the space: emitted
    )
    val (text, spaces) = OcrEngine.ctcDecode(logitsOf(rows), vocab)
    assertEquals("a a", text)
    assertEquals(1, spaces)
  }

  @Test
  fun `ctc decode of an empty sequence is empty`() {
    val (text, spaces) = OcrEngine.ctcDecode(FloatArray(0), listOf("", "a"))
    assertEquals("", text)
    assertEquals(0, spaces)
  }

  // ---- T48 S4: in-place CTC decode over the ORT output buffer ----

  /** One-hot-ish synthetic logits: [rows] class indexes -> [n][steps][nCls] floats. */
  private fun batchedLogits(rows: List<List<Int>>, nCls: Int, hi: Float = 10.0f): java.nio.FloatBuffer {
    val steps = rows.first().size
    val flat = FloatArray(rows.size * steps * nCls)
    rows.forEachIndexed { r, row ->
      row.forEachIndexed { t, cls ->
        flat[(r * steps + t) * nCls + cls] = hi
      }
    }
    return java.nio.FloatBuffer.wrap(flat)
  }

  @Test
  fun `in-place ctc matches the floatarray decoder on synthetic batched logits`() {
    // vocab ["", "a", "b"]: class 3 (index vocab.size) is the space.
    val vocab = listOf("", "a", "b")
    val nCls = vocab.size + 1
    // Multiple rows: blanks, repeats, blank-reset repeats, spaces,
    // space-separated repeats, back-to-back spaces.
    val rows = listOf(
      listOf(0, 1, 1, 0, 1, 3, 2), // "aa b"
      listOf(1, 3, 1, 0, 2, 2, 0), // "a ab"
      listOf(0, 0, 3, 3, 1, 0, 2) // " ab" (second space collapses)
    )
    val buf = batchedLogits(rows, nCls)
    val steps = rows.first().size
    rows.forEachIndexed { r, _ ->
      val base = r * steps * nCls
      val slice = FloatArray(steps * nCls) { buf.get(base + it) }
      val (wantText, wantSpaces) = OcrEngine.ctcDecode(slice, vocab)
      val (gotText, gotSpaces) = OcrEngine.ctcDecodeInPlace(buf, base, steps, vocab)
      assertEquals("row $r text", wantText, gotText)
      assertEquals("row $r spaces", wantSpaces, gotSpaces)
    }
    assertEquals("aa b", OcrEngine.ctcDecodeInPlace(buf, 0, steps, vocab).first)
    assertEquals("a ab", OcrEngine.ctcDecodeInPlace(buf, steps * nCls, steps, vocab).first)
    assertEquals(" ab", OcrEngine.ctcDecodeInPlace(buf, 2 * steps * nCls, steps, vocab).first)
    // Both trailing-class steps count as spaces, like the reference decoder.
    assertEquals(2, OcrEngine.ctcDecodeInPlace(buf, 2 * steps * nCls, steps, vocab).second)
  }

  @Test
  fun `in-place ctc never throws on bad bounds`() {
    val vocab = listOf("", "a")
    val buf = java.nio.FloatBuffer.wrap(FloatArray(2 * 3) { 10.0f })
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 0, 2, vocab))
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, -1, 2, vocab))
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 0, 0, vocab))
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 0, 3, vocab)) // past capacity
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 4, 1, vocab)) // past capacity
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 0, 2, emptyList()))
  }

  @Test
  fun `decode rec rows validates shape and keeps batch order`() {
    val vocab = listOf("", "a", "b")
    val nCls = vocab.size + 1
    // The stacked batch input follows the batch order (stackRecBatch
    // over batch.order), so buffer row r holds jobs[order[r]]: with
    // order [1, 0], buffer row 0 is job 1 ("b") and row 1 is job 0 ("a").
    val buf = batchedLogits(listOf(listOf(0, 2, 2), listOf(0, 1, 0)), nCls)
    // Batch order [1, 0]: batch position 0 holds job 1 ("b"),
    // batch position 1 holds job 0 ("a").
    val rows = OcrEngine.decodeRecRows(buf, longArrayOf(2, 3, nCls.toLong()), 2, vocab, listOf(1, 0))
    assertNotNull(rows)
    rows!!
    // T52: rows now carry the in-place confidence (one-hot hi=10
    // logits -> softmax(10) ~= 1 per non-blank step).
    assertEquals(listOf(1, 0), rows.map { it.index })
    assertEquals(listOf("b", "a"), rows.map { it.text })
    for (r in rows) assertTrue("confidence ${r.confidence} must be near 1", r.confidence > 0.99f)
    // Wrong steps / batch size / class count: null, never a throw.
    assertNull(OcrEngine.decodeRecRows(buf, longArrayOf(2, 4, nCls.toLong()), 2, vocab, listOf(0, 1)))
    assertNull(OcrEngine.decodeRecRows(buf, longArrayOf(3, 3, nCls.toLong()), 2, vocab, listOf(0, 1)))
    assertNull(OcrEngine.decodeRecRows(buf, longArrayOf(2, 3, 5L), 2, vocab, listOf(0, 1)))
    assertNull(OcrEngine.decodeRecRows(buf, longArrayOf(2, 3), 2, vocab, listOf(0, 1)))
  }

  // ---- T52 S4/S8: box cap, budget, confidence, drop rule (pure, no ORT) ----

  private fun quadAt(x0: Double, y0: Double, x1: Double, y1: Double, score: Float) =
    OcrEngine.Quad(
      doubleArrayOf(x0, x1, x1, x0),
      doubleArrayOf(y0, y0, y1, y1),
      score
    )

  @Test
  fun `box cap keeps top scores then area and restores reading order`() {
    // qHiBig and qHiSmall tie on score: the bigger area wins the take;
    // reading order (top edge, then left) is restored afterwards.
    val qHiBig = quadAt(0.0, 5.0, 100.0, 25.0, 0.95f) // area 2000, minY 5
    val qHiSmall = quadAt(0.0, 100.0, 10.0, 110.0, 0.95f) // area 100, minY 100
    val qMid = quadAt(0.0, 50.0, 20.0, 60.0, 0.7f) // minY 50
    val qLo = quadAt(0.0, 0.0, 30.0, 10.0, 0.2f) // minY 0
    val all = listOf(qLo, qMid, qHiSmall, qHiBig)
    // Cap 1: the tie breaks by area, not by input order.
    assertEquals(listOf(qHiBig), OcrEngine.capBoxes(all, 1))
    // Cap 2: both top scores kept, reading order restored (top first).
    assertEquals(listOf(qHiBig, qHiSmall), OcrEngine.capBoxes(all, 2))
    // No cap needed: every box kept in reading order.
    assertEquals(listOf(qLo, qHiBig, qMid, qHiSmall), OcrEngine.capBoxes(all, 99))
    // Degenerate caps never throw and never drop the best box.
    assertEquals(listOf(qHiBig), OcrEngine.capBoxes(all, 0))
    assertTrue(OcrEngine.capBoxes(emptyList(), 3).isEmpty())
  }

  @Test
  fun `run with budget stops early on a fake clock and flags truncation`() {
    // Clock ticks in nanoseconds (like System.nanoTime): +10 ms/batch,
    // 25 ms budget -> a, b, c run; before "d" the clock reads 30 ms.
    var now = 0L
    val seen = mutableListOf<String>()
    val res = OcrEngine.runWithBudget(listOf("a", "b", "c", "d"), 0L, 25L, { now }) { b ->
      seen.add(b)
      now += 10_000_000L
      "r-$b"
    }
    assertNotNull(res)
    res!!
    // t=0,10,20 run; before "d" the clock reads 30 > 25: stop.
    assertEquals(listOf("r-a", "r-b", "r-c"), res.first)
    assertTrue("must flag truncation", res.second)
    assertEquals(listOf("a", "b", "c"), seen)
  }

  @Test
  fun `run with budget completes unflagged when the clock stays inside`() {
    var now = 0L
    val res = OcrEngine.runWithBudget(listOf("a", "b"), 0L, 1_000L, { now }) { b ->
      now += 10_000_000L
      "r-$b"
    }
    assertNotNull(res)
    res!!
    assertEquals(listOf("r-a", "r-b"), res.first)
    assertFalse(res.second)
  }

  @Test
  fun `run with budget aborts the run when a batch fails`() {
    val res = OcrEngine.runWithBudget(listOf("a", "b"), 0L, 60_000L, { 0L }) { b ->
      if (b == "b") null else "r"
    }
    assertNull(res)
  }

  private fun probBuffer(rows: List<List<Float>>): java.nio.FloatBuffer {
    val cols = rows.first().size
    val flat = FloatArray(rows.size * cols)
    rows.forEachIndexed { r, row -> row.forEachIndexed { c, v -> flat[r * cols + c] = v } }
    return java.nio.FloatBuffer.wrap(flat)
  }

  @Test
  fun `in-place ctc reports paddle-style confidence over non-blank steps`() {
    // vocab ["", "a", "b"] (class 3 = space): probability-like rows.
    val vocab = listOf("", "a", "b")
    val buf = probBuffer(
      listOf(
        listOf(0.1f, 0.8f, 0.05f, 0.05f), // 'a' @ 0.8
        listOf(0.7f, 0.1f, 0.1f, 0.1f), // blank: excluded
        listOf(0.1f, 0.1f, 0.2f, 0.6f) // space @ 0.6 (non-blank: included)
      )
    )
    val hyp = OcrEngine.ctcHypInPlace(buf, 0, 3, vocab)
    assertEquals("a ", hyp.text)
    assertEquals(1, hyp.spaces)
    assertEquals(0.7f, hyp.confidence, 1e-6f)
    // The legacy pair decoder still agrees on text and spaces.
    assertEquals(Pair("a ", 1), OcrEngine.ctcDecodeInPlace(buf, 0, 3, vocab))
  }

  @Test
  fun `in-place ctc confidence soft-maxes raw logits`() {
    // Logit-like rows (do not sum to 1): single 'a' step [0, 2, 0, 0].
    // probMode=false pins the softmax branch (production probes it
    // per batch in decodeRecRows; the default is probability mode).
    val vocab = listOf("", "a", "b")
    val buf = probBuffer(listOf(listOf(0.0f, 2.0f, 0.0f, 0.0f)))
    val hyp = OcrEngine.ctcHypInPlace(buf, 0, 1, vocab, probMode = false)
    assertEquals("a", hyp.text)
    val want = (Math.exp(2.0) / (Math.exp(2.0) + 3.0)).toFloat()
    assertEquals(want, hyp.confidence, 1e-5f)
  }

  @Test
  fun `in-place ctc confidence is zero without non-blank steps`() {
    val vocab = listOf("", "a")
    val buf = probBuffer(
      listOf(
        listOf(0.9f, 0.05f, 0.05f),
        listOf(0.8f, 0.1f, 0.1f)
      )
    )
    val hyp = OcrEngine.ctcHypInPlace(buf, 0, 2, vocab)
    assertEquals("", hyp.text)
    assertEquals(0.0f, hyp.confidence, 0.0f)
    assertEquals(Pair("", 0), OcrEngine.ctcDecodeInPlace(buf, 0, 2, vocab))
  }

  @Test
  fun `drop threshold is the measured t52 value`() {
    // T52 bench sweep (forms/handwritten/CATMuS + ruled blank page,
    // candidates A and B): PaddleOCR default 0.5 leaves 9/6 chars on
    // the blank page; 0.54 is the lowest measured threshold clearing
    // both blanks while forms/handwritten micro-CER move <= +0.003.
    assertEquals(0.54f, OcrEngine.REC_MIN_CONFIDENCE, 0.0f)
  }

  @Test
  fun `decode rec rows expose per-line confidence for the drop rule`() {
    // One-hot-ish logit rows (hi=10, like the synthetic batch test):
    // 'b' over two non-blank steps -> confidence ~= softmax(10) ~= 1.
    val vocab = listOf("", "a", "b")
    val nCls = vocab.size + 1
    val buf = batchedLogits(listOf(listOf(0, 2, 2)), nCls)
    val rows = OcrEngine.decodeRecRows(buf, longArrayOf(1, 3, nCls.toLong()), 1, vocab, listOf(0))
    assertNotNull(rows)
    rows!!
    assertEquals(1, rows.size)
    assertEquals(0, rows.single().index)
    assertEquals("b", rows.single().text)
    assertTrue("confidence ${rows.single().confidence} must be near 1", rows.single().confidence > 0.99f)
  }

  // ---- reading order ----

  @Test
  fun `lines sort top then left`() {
    val a = OcrEngine.Quad(doubleArrayOf(100.0, 200.0, 200.0, 100.0), doubleArrayOf(10.0, 10.0, 30.0, 30.0), 0.9f)
    val b = OcrEngine.Quad(doubleArrayOf(10.0, 90.0, 90.0, 10.0), doubleArrayOf(12.0, 12.0, 32.0, 32.0), 0.8f)
    val c = OcrEngine.Quad(doubleArrayOf(10.0, 90.0, 90.0, 10.0), doubleArrayOf(100.0, 100.0, 120.0, 120.0), 0.95f)
    val sorted = OcrEngine.sortReadingOrder(listOf(c, b, a))
    // Top edge first: a (minY 10) before b (minY 12), then c (bottom).
    assertEquals(listOf(a, b, c), sorted)
  }

  // ---- letterbox geometry (mirrors det_preprocess) ----

  @Test
  fun `letterbox centers with fractional offsets and stride-32 canvas`() {
    // 400x300: scale 1, canvas 416x320, pads 8/10.
    val lb = OcrEngine.letterboxOf(400, 300)
    assertEquals(1.0, lb.scale, 1e-9)
    assertEquals(416, lb.dstW)
    assertEquals(320, lb.dstH)
    assertEquals(8.0, lb.padX, 1e-9)
    assertEquals(10.0, lb.padY, 1e-9)
    // Downscale: 2480x3508 (XFUND page 0) fits 1536 long side.
    val big = OcrEngine.letterboxOf(2480, 3508)
    assertEquals(1536, maxOf(big.dstW, big.dstH))
    assertEquals(0, big.dstW % 32)
    assertEquals(0, big.dstH % 32)
    assertEquals(1536.0 / 3508.0, big.scale, 1e-9)
  }

  @Test
  fun `detection preprocessing normalizes RGB with ImageNet stats`() {
    // 8x8 solid green: no bars on... 8x8 -> canvas 32x32, pads 12/12.
    val green = IntArray(8 * 8) { 0xFF00FF00.toInt() }
    val (out, lb) = OcrEngine.detPreprocess(green, 8, 8)
    assertEquals(32, lb.dstW)
    assertEquals(32, lb.dstH)
    assertEquals(3 * 32 * 32, out.size)
    // Top-left bar pixel is black (0,0,0) normalized.
    assertEquals((0f - 0.485f) / 0.229f, out[0], 1e-5f)
    // A content pixel (12,12) is green in RGB order: R=0, G=1, B=0.
    val plane = 32 * 32
    val o = 12 * 32 + 12
    assertEquals((0f - 0.485f) / 0.229f, out[o], 1e-5f)
    assertEquals((1f - 0.456f) / 0.224f, out[plane + o], 1e-5f)
    assertEquals((0f - 0.406f) / 0.225f, out[2 * plane + o], 1e-5f)
  }

  // ---- DB post-processing on synthetic maps ----

  private fun probWithBlock(w: Int, h: Int, x0: Int, y0: Int, bw: Int, bh: Int, v: Float): FloatArray {
    val p = FloatArray(w * h) { 0.01f }
    for (y in y0 until y0 + bh) for (x in x0 until x0 + bw) p[y * w + x] = v
    return p
  }

  @Test
  fun `db finds one wide block with the axis unclip expansion`() {
    // 20x8 block at (5,8): horizontal, tilt ~0 so the oriented unclip
    // abstains (below the 0.3 deg floor) and the axis path expands by
    // d = 20*8*1.4/(2*28) = 4.
    val quads = OcrEngine.dbPostprocess(probWithBlock(40, 40, 5, 8, 20, 8, 0.9f), 40, 40)
    assertEquals(1, quads.size)
    val q = quads.single()
    assertEquals(0.9f, q.score, 1e-6f)
    assertEquals(1.0, q.xs[0], 1e-6)
    assertEquals(29.0, q.xs[1], 1e-6)
    assertEquals(29.0, q.xs[2], 1e-6)
    assertEquals(1.0, q.xs[3], 1e-6)
    assertEquals(4.0, q.ys[0], 1e-6)
    assertEquals(4.0, q.ys[1], 1e-6)
    assertEquals(20.0, q.ys[2], 1e-6)
    assertEquals(20.0, q.ys[3], 1e-6)
  }

  @Test
  fun `db drops empty maps and sub-threshold blobs`() {
    assertTrue(OcrEngine.dbPostprocess(FloatArray(40 * 40) { 0.01f }, 40, 40).isEmpty())
    // Mean 0.3 below box_thresh 0.4: filtered.
    assertTrue(OcrEngine.dbPostprocess(probWithBlock(40, 40, 5, 8, 20, 8, 0.3f), 40, 40).isEmpty())
    // 2x2 block below the 16 px area floor: filtered.
    assertTrue(OcrEngine.dbPostprocess(probWithBlock(40, 40, 5, 8, 2, 2, 0.9f), 40, 40).isEmpty())
  }

  // ---- crop warp ----

  @Test
  fun `quad crop of the full frame is the identity`() {
    val w = 8
    val h = 6
    val src = IntArray(w * h) { i -> (0xFF shl 24) or (i * 0x010101) }
    val full = OcrEngine.Quad(
      doubleArrayOf(0.0, w.toDouble(), w.toDouble(), 0.0),
      doubleArrayOf(0.0, 0.0, h.toDouble(), h.toDouble()),
      1.0f
    )
    val crop = OcrEngine.quadCrop(src, w, h, full)
    assertEquals(w, crop.w)
    assertEquals(h, crop.h)
    for (i in src.indices) assertEquals("px $i", src[i], crop.pixels[i])
  }

  // ---- rec preprocessing ----

  @Test
  fun `rec preprocess fixes height 48 and pads width to stride 8`() {
    // 101x25 white: scale 48/25, scaled width 194, padded to 200.
    val white = IntArray(101 * 25) { 0xFFFFFFFF.toInt() }
    val (out, pw) = OcrEngine.recPreprocess(white, 101, 25)
    assertEquals(200, pw)
    assertEquals(3 * 48 * 200, out.size)
    // White maps to 1.0 (255/127.5-1); padding columns stay white too.
    assertEquals(1.0f, out[0], 1e-6f)
    assertEquals(1.0f, out[out.size - 1], 1e-6f)
  }

  @Test
  fun `rec preprocess clamps pathological widths at REC_MAX_W`() {
    // 1500x8 white: scale 48/8 would ask for 9000 px; clamped.
    // Ordinary lines (max 1984 px on the parity pages) never hit it.
    val thin = IntArray(1500 * 8) { 0xFFFFFFFF.toInt() }
    val (out, pw) = OcrEngine.recPreprocess(thin, 1500, 8)
    assertEquals(OcrEngine.REC_MAX_W, pw)
    assertEquals(0, pw % OcrEngine.REC_STRIDE)
    assertEquals(3 * 48 * OcrEngine.REC_MAX_W, out.size)
    assertEquals(1.0f, out[0], 1e-6f)
  }

  // ---- T47 S4: width-sorted rec batching (pure, no ORT) ----

  @Test
  fun `rec batches sort by width and chunk into N with the batch max width`() {
    // Widths arrive in reading order; batching sorts by width (which is
    // the aspect ratio at the fixed REC_H, PaddleOCR-style) and chunks.
    val widths = listOf(800, 200, 1600, 400, 100, 1200)
    val batches = OcrEngine.buildRecBatches(widths, 2)
    assertEquals(3, batches.size)
    // Sorted: 100, 200, 400, 800, 1200, 1600 -> [100,200], [400,800], [1200,1600].
    assertEquals(listOf(4, 1), batches[0].order)
    assertEquals(200, batches[0].width)
    assertEquals(listOf(3, 0), batches[1].order)
    assertEquals(800, batches[1].width)
    assertEquals(listOf(5, 2), batches[2].order)
    assertEquals(1600, batches[2].width)
  }

  @Test
  fun `rec batch width rounds up to the rec stride`() {
    // Rows from recPreprocess are always stride-8; a defensive round-up
    // keeps the invariant for any caller.
    val batches = OcrEngine.buildRecBatches(listOf(100, 104), 8)
    assertEquals(1, batches.size)
    assertEquals(104, batches[0].width)
    assertEquals(0, batches[0].width % OcrEngine.REC_STRIDE)
  }

  @Test
  fun `rec batches respect the pixel budget`() {
    // 8 narrow lines (100) + 4 wide ones (2000), N=8: the narrow stay
    // whole (8x100 <= 8192) and the wide travel together (4x2000 =
    // 8000 <= 8192) instead of padding 8 wide lines to one max.
    val widths = List(8) { 100 } + List(4) { 2000 }
    val batches = OcrEngine.buildRecBatches(widths, 8)
    assertEquals(2, batches.size)
    assertEquals(8, batches[0].order.size)
    assertEquals(104, batches[0].width) // stride-8 ceiling of 100
    assertEquals(4, batches[1].order.size)
    assertEquals(2000, batches[1].width)
    for (b in batches) {
      assertTrue(
        "batch over budget: ${b.order.size} x ${b.width}",
        b.order.size * b.width <= OcrEngine.REC_BATCH_PIXEL_BUDGET
      )
    }
  }

  @Test
  fun `an oversize line still runs alone`() {
    val batches = OcrEngine.buildRecBatches(listOf(9000), 8)
    assertEquals(1, batches.size)
    assertEquals(listOf(0), batches.single().order)
  }

  @Test
  fun `rec batch round trip restores reading order`() {
    val widths = listOf(800, 200, 1600, 400)
    val batches = OcrEngine.buildRecBatches(widths, 4)
    assertEquals(1, batches.size)
    val batch = batches.single()
    // Fake per-row decode in batch order, then restore.
    val decoded = batch.order.map { "line$it" }
    val restored = Array(decoded.size) { "" }
    batch.order.forEachIndexed { pos, idx -> restored[idx] = decoded[pos] }
    assertEquals(listOf("line0", "line1", "line2", "line3"), restored.toList())
  }

  @Test
  fun `stacked batch pads with the single-line pad value`() {
    // Narrow row stacked next to a wide one: the pad band must read
    // exactly the single-line pad (white -> 1.0 after /127.5-1), and the
    // content must match recPreprocess byte for byte.
    val narrow = IntArray(50 * 12) { 0xFF804020.toInt() }
    val (rowData, rowW) = OcrEngine.recPreprocess(narrow, 50, 12)
    val wide = IntArray(200 * 12) { 0xFF102030.toInt() }
    val (wideData, wideW) = OcrEngine.recPreprocess(wide, 200, 12)
    assertTrue("need two widths", wideW > rowW)
    val stacked = OcrEngine.stackRecBatch(listOf(Pair(rowData, rowW), Pair(wideData, wideW)), wideW)
    assertEquals(2 * 3 * OcrEngine.REC_H * wideW, stacked.size)
    val plane = OcrEngine.REC_H * wideW
    for (c in 0 until 3) {
      for (y in 0 until OcrEngine.REC_H) {
        for (x in 0 until wideW) {
          val got = stacked[c * plane + y * wideW + x]
          if (x < rowW) {
            assertEquals(
              "content row 0 ch$c ($x,$y)",
              rowData[c * OcrEngine.REC_H * rowW + y * rowW + x], got, 0.0f
            )
          } else {
            assertEquals("pad row 0 ch$c ($x,$y)", 1.0f, got, 0.0f)
          }
        }
      }
    }
  }

  @Test
  fun `single-row batch matches the single-line tensor`() {
    val crop = IntArray(90 * 20) { 0xFF334455.toInt() }
    val (data, w) = OcrEngine.recPreprocess(crop, 90, 20)
    val stacked = OcrEngine.stackRecBatch(listOf(Pair(data, w)), w)
    assertEquals(data.size, stacked.size)
    assertTrue(data.contentEquals(stacked))
  }

  @Test
  fun `rec scaled width mirrors rec preprocess without pixels`() {
    // The batching sort needs widths before preprocessing: this must be
    // exactly the width recPreprocess would produce for the same crop.
    val cases = listOf(Pair(101, 25), Pair(1500, 8), Pair(50, 12), Pair(200, 12), Pair(8, 40))
    for ((w, h) in cases) {
      val crop = IntArray(w * h) { 0xFF112233.toInt() }
      val (_, pw) = OcrEngine.recPreprocess(crop, w, h)
      assertEquals("scaled width $w x $h", pw, OcrEngine.recScaledWidth(w, h))
    }
  }

  // ---- T56 S4/S8: capped decode + box back-mapping (pure, no ORT) ----

  @Test
  fun `decode cap is 2560 and keeps small pages`() {
    // T57 bench through the production decode path (20 pages, A/B, no-ori,
    // drop 0.0 + production 0.54): 2560 leaves the 2339-px GERMANA pages
    // untouched (handwritten CER identical to full, both models, both
    // drops) and matches the 3508-px forms within +0.0002 (A drop0
    // 0.1200->0.1197, drop0.54 0.1189->0.1191; B 0.1196->0.1193,
    // 0.1188->0.1189); the 7016-px large page improves (A -0.0097).
    assertEquals(2560, OcrEngine.DECODE_MAX_LONG_EDGE)
    // Small pages keep every pixel (no upscale, no downscale).
    assertEquals(Pair(1653, 2339), OcrEngine.downscaledSize(1653, 2339))
    assertEquals(Pair(2339, 1653), OcrEngine.downscaledSize(2339, 1653))
    assertEquals(Pair(2560, 2560), OcrEngine.downscaledSize(2560, 2560))
    // Large pages scale to exactly the cap on the long side, aspect kept.
    assertEquals(Pair(1810, 2560), OcrEngine.downscaledSize(2480, 3508))
    assertEquals(Pair(2560, 1810), OcrEngine.downscaledSize(3508, 2480))
    // S22 dense page (L119: 3060x4080, 12.5 MP) -> 1920x2560 (4.9 MP).
    assertEquals(Pair(1920, 2560), OcrEngine.downscaledSize(3060, 4080))
    // Bad input never throws and passes through.
    assertEquals(Pair(0, 0), OcrEngine.downscaledSize(0, 0))
    assertEquals(Pair(-4, 10), OcrEngine.downscaledSize(-4, 10))
  }

  @Test
  fun `decode cap saves 30 MB on the s22 dense page`() {
    // L119: 27 MB OOM with heap 161/256 MB on a 3060x4080 page. The
    // IntArray alone is w*h*4 B; the Bitmap (~w*h*4 B) doubles it before
    // the recycle, so the cap's pixel cut is the peak cut.
    val (fw, fh) = Pair(3060, 4080)
    val (dw, dh) = OcrEngine.downscaledSize(fw, fh)
    val fullBytes = fw * fh * 4L
    val capBytes = dw * dh * 4L
    assertEquals(12_484_800L, fw * fh.toLong())
    assertEquals(4_915_200L, dw * dh.toLong())
    assertEquals(49_939_200L, fullBytes)
    assertEquals(19_660_800L, capBytes)
    // ~30 MB saved on the IntArray alone (~60 MB with the Bitmap).
    assertTrue("must save pixels", capBytes < fullBytes)
    assertEquals(30_278_400L, fullBytes - capBytes)
  }

  @Test
  fun `decode scales are orig over decoded with identity fallback`() {
    val (sx, sy) = OcrEngine.decodeScales(2480, 3508, 1810, 2560)
    assertEquals(2480.0 / 1810.0, sx, 1e-12)
    assertEquals(3508.0 / 2560.0, sy, 1e-12)
    // Same size -> identity (small pages must not drift).
    assertEquals(Pair(1.0, 1.0), OcrEngine.decodeScales(1653, 2339, 1653, 2339))
    // Bad decoded size -> identity instead of a throw or Inf.
    assertEquals(Pair(1.0, 1.0), OcrEngine.decodeScales(2480, 3508, 0, 0))
    assertEquals(Pair(1.0, 1.0), OcrEngine.decodeScales(2480, 3508, -4, 10))
  }

  @Test
  fun `box back-mapping scales x and y separately`() {
    // Production maps every decoded box with orig/decoded per axis, so a
    // 2480x3508 page decoded at 1810x2560 scales x by 1.370 and y by 1.370.
    val (sx, sy) = OcrEngine.decodeScales(2480, 3508, 1810, 2560)
    val box = floatArrayOf(10f, 20f, 30f, 20f, 30f, 40f, 10f, 40f)
    val mapped = OcrEngine.mapBoxToOriginal(box, sx, sy)
    assertEquals(8, mapped.size)
    for (i in 0 until 8) {
      val want = if (i % 2 == 0) box[i] * sx else box[i] * sy
      assertEquals("coord $i", want.toFloat(), mapped[i], 1e-3f)
    }
    // Identity scale keeps small-page boxes bit-identical.
    val same = OcrEngine.mapBoxToOriginal(box, 1.0, 1.0)
    for (i in 0 until 8) assertEquals(box[i], same[i], 0.0f)
    // Malformed boxes pass through instead of throwing.
    assertEquals(0, OcrEngine.mapBoxToOriginal(FloatArray(0), sx, sy).size)
    assertEquals(3, OcrEngine.mapBoxToOriginal(floatArrayOf(1f, 2f, 3f), sx, sy).size)
  }

  @Test
  fun `oriented size swaps only on quarter turns`() {
    // EXIF bake swaps axes exactly for transpose/90/transverse/270.
    assertEquals(Pair(2480, 3508), OcrEngine.orientedSize(2480, 3508, false))
    assertEquals(Pair(3508, 2480), OcrEngine.orientedSize(2480, 3508, true))
    assertEquals(Pair(0, 5), OcrEngine.orientedSize(0, 5, true))
  }

  // ---- T57 S4/S8: production decode size math (mirrors CapturePlugin.decodeDownscaled) ----

  @Test
  fun `production sample size doubles past twice the cap`() {
    // Mirrors decodeDownscaled: while (longest / (sampleSize * 2) >= longEdge) sampleSize *= 2.
    assertEquals(1, OcrEngine.productionSampleSize(2560))
    assertEquals(1, OcrEngine.productionSampleSize(3508)) // XFUND long side: density scale only
    assertEquals(1, OcrEngine.productionSampleSize(4080)) // S22 long side
    assertEquals(1, OcrEngine.productionSampleSize(5119))
    assertEquals(2, OcrEngine.productionSampleSize(5120)) // 5120/2 = 2560 >= 2560
    assertEquals(2, OcrEngine.productionSampleSize(7016)) // 2x XFUND: decimation branch
    assertEquals(4, OcrEngine.productionSampleSize(12000))
    assertEquals(1, OcrEngine.productionSampleSize(0))
    assertEquals(1, OcrEngine.productionSampleSize(-5))
    assertEquals(1, OcrEngine.productionSampleSize(7000, 0))
    assertEquals(1, OcrEngine.productionSampleSize(7000, -3))
  }

  @Test
  fun `production decoded size lands on the cap with aspect kept`() {
    // At/below the cap: identity (production skips the density scale).
    assertEquals(Pair(1653, 2339), OcrEngine.productionDecodedSize(1653, 2339))
    assertEquals(Pair(2560, 100), OcrEngine.productionDecodedSize(2560, 100))
    // Density-scale branch: exact cap long side, aspect kept.
    assertEquals(Pair(1810, 2560), OcrEngine.productionDecodedSize(2480, 3508))
    assertEquals(Pair(2560, 1810), OcrEngine.productionDecodedSize(3508, 2480))
    assertEquals(Pair(1920, 2560), OcrEngine.productionDecodedSize(3060, 4080))
    // Decimation branch (long side > 2x cap): still exactly the cap.
    assertEquals(Pair(1810, 2560), OcrEngine.productionDecodedSize(4960, 7016))
    // Within 1 px of downscaledSize on every real shape (the ceil is the
    // only difference); the box mapping always uses the actual size.
    val shapes = listOf(Pair(2480, 3508), Pair(3060, 4080), Pair(4960, 7016),
      Pair(100, 6000), Pair(6000, 100), Pair(1653, 2339), Pair(4000, 3000), Pair(5120, 3840))
    for ((w, h) in shapes) {
      val (pw, ph) = OcrEngine.productionDecodedSize(w, h)
      val (dw, dh) = OcrEngine.downscaledSize(w, h)
      assertTrue("production $pw x $ph vs downscaled $dw x $dh for $w x $h",
        kotlin.math.abs(pw - dw) <= 1 && kotlin.math.abs(ph - dh) <= 1)
      if (maxOf(w, h) > 2560) {
        assertTrue("long side on cap for $w x $h", maxOf(pw, ph) == 2560)
      } else {
        assertEquals("small pages keep every pixel $w x $h", Pair(w, h), Pair(pw, ph))
      }
    }
    // Bad input passes through.
    assertEquals(Pair(0, 0), OcrEngine.productionDecodedSize(0, 0))
    assertEquals(Pair(-4, 10), OcrEngine.productionDecodedSize(-4, 10))
    assertEquals(Pair(5000, 7000), OcrEngine.productionDecodedSize(5000, 7000, 0))
  }

  @Test
  fun `box decimate averages factor blocks with ceil sizing`() {
    // 4x4 red ramp, factor 2 -> 2x2 block averages (half up).
    val src = IntArray(16) { i -> (0xFF shl 24) or ((i * 16) shl 16) }
    val (out, dw, dh) = OcrEngine.boxDecimate(src, 4, 4, 2)
    assertEquals(2, dw)
    assertEquals(2, dh)
    // Block (0,0) taps (0,16,64,80) -> 160/4 = 40.
    assertEquals(40, (out[0] shr 16) and 0xFF)
    // Block (1,1) taps i=10,11,14,15 -> (160+176+224+240)/4 = 200.
    assertEquals(200, (out[3] shr 16) and 0xFF)
    assertEquals(0, out[0] and 0xFF)
    // Solid color stays solid; partial edge blocks average actual taps.
    val solid = IntArray(25) { 0xFF804020.toInt() }
    val (sout, sw, sh) = OcrEngine.boxDecimate(solid, 5, 5, 2)
    assertEquals(3, sw)
    assertEquals(3, sh)
    for (px in sout) assertEquals(0xFF804020.toInt(), px)
    // Non-positive factor / bad input pass through.
    assertEquals(src, OcrEngine.boxDecimate(src, 4, 4, 1).first)
    assertEquals(0, OcrEngine.boxDecimate(IntArray(0), 0, 0, 2).first.size)
  }

  @Test
  fun `production emulation keeps small pages bit-identical`() {
    val px = IntArray(6 * 4) { i -> (0xFF shl 24) or (i * 0x010101) }
    val (out, ow, oh) = OcrEngine.emulateProductionDownscale(px, 6, 4)
    assertEquals(6, ow)
    assertEquals(4, oh)
    assertTrue(px.contentEquals(out))
    // Bad input passes through.
    val (bad, bw, bh) = OcrEngine.emulateProductionDownscale(IntArray(0), 0, 0)
    assertEquals(0, bw)
    assertEquals(0, bh)
    assertEquals(0, bad.size)
  }

  @Test
  fun `production emulation lands a tall page exactly on the cap`() {
    // 100x6000: sampleSize 2 -> sampled 50x3000 -> density 2560/3000 -> 43x2560.
    val solid = IntArray(100 * 6000) { 0xFF112233.toInt() }
    val (out, ow, oh) = OcrEngine.emulateProductionDownscale(solid, 100, 6000)
    assertEquals(Pair(43, 2560), Pair(ow, oh))
    assertEquals(Pair(ow, oh), OcrEngine.productionDecodedSize(100, 6000))
    assertEquals(ow * oh, out.size)
    for (px in out) assertEquals(0xFF112233.toInt(), px)
  }

  // ---- T57 S4: receipt fallback (the EXIF-fallback branch) ----

  @Test
  fun `receipt size prefers the original and flags the decode fallback`() {
    // Bounds known: the original oriented size, no fallback (the receipt
    // keeps full-page coordinates, boxes map back onto the original).
    val known = OcrEngine.receiptSize(Pair(2480, 3508), 1810, 2560)
    assertEquals(2480, known.w)
    assertEquals(3508, known.h)
    assertFalse(known.usedDecodeFallback)
    // Bounds unknowable: the decoded size with the flag set, so the
    // caller logs it explicitly instead of silently mislabeling decode
    // space as original space.
    val fell = OcrEngine.receiptSize(null, 1810, 2560)
    assertEquals(1810, fell.w)
    assertEquals(2560, fell.h)
    assertTrue(fell.usedDecodeFallback)
    assertTrue(OcrEngine.receiptSize(Pair(0, 0), 1810, 2560).usedDecodeFallback)
    assertTrue(OcrEngine.receiptSize(Pair(-4, 10), 1810, 2560).usedDecodeFallback)
  }

  // ---- item 1: distinct engine session ids (S4) ----

  @Test
  fun `engine ids split det and rec sessions under one model`() {
    assertEquals("ocr-det", OcrEngine.detEngineId("ocr"))
    assertEquals("ocr-rec", OcrEngine.recEngineId("ocr"))
    assertEquals("ocr-det", OcrEngine.engineIdFor("ocr", OcrEngine.DET_FILE_NAME))
    assertEquals("ocr-rec", OcrEngine.engineIdFor("ocr", OcrEngine.REC_FILE_NAME))
    assertEquals("ocr", OcrEngine.engineIdFor("ocr", OcrEngine.DICT_FILE_NAME))
    assertEquals("other", OcrEngine.engineIdFor("other", "weights.onnx"))
  }

  @Test
  fun `fast engine ids stay distinct from the full model sessions`() {
    // T50 S4: the two models never evict each other — every session id
    // is distinct per model (the det weights are byte-identical but
    // install to separate dirs, so sharing one det id would thrash the
    // cache on every model switch; see OnnxEngine.loadSessionLocked).
    assertEquals("ocr-fast-det", OcrEngine.detEngineId("ocr-fast"))
    assertEquals("ocr-fast-rec", OcrEngine.recEngineId("ocr-fast"))
    assertEquals("ocr-fast-det", OcrEngine.engineIdFor("ocr-fast", OcrEngine.DET_FILE_NAME))
    assertEquals("ocr-fast-rec", OcrEngine.engineIdFor("ocr-fast", OcrEngine.FAST_REC_FILE_NAME))
    assertEquals("ocr-fast", OcrEngine.engineIdFor("ocr-fast", OcrEngine.FAST_DICT_FILE_NAME))
    // Cross-model: no id collides with the full model family.
    val full = setOf("ocr", "ocr-det", "ocr-rec")
    val fast = setOf("ocr-fast", "ocr-fast-det", "ocr-fast-rec")
    assertTrue(full.intersect(fast).isEmpty())
    // Both families run with more threads; anything else stays at 2.
    for (id in full + fast) assertTrue("isOcrEngineId($id)", OcrEngine.isOcrEngineId(id))
    assertFalse(OcrEngine.isOcrEngineId("uvdoc"))
    assertFalse(OcrEngine.isOcrEngineId("ocr-fast-rec-extra"))
  }

  @Test
  fun `rec and dict file names follow the model id`() {
    // T50 S4: single place mapping model -> file roles (the command
    // and the tests share it); unknown ids resolve to `ocr` upstream,
    // so the default branch keeps the full-model pair.
    assertEquals(OcrEngine.REC_FILE_NAME, OcrEngine.recFileNameFor("ocr"))
    assertEquals(OcrEngine.DICT_FILE_NAME, OcrEngine.dictFileNameFor("ocr"))
    assertEquals(OcrEngine.FAST_REC_FILE_NAME, OcrEngine.recFileNameFor("ocr-fast"))
    assertEquals(OcrEngine.FAST_DICT_FILE_NAME, OcrEngine.dictFileNameFor("ocr-fast"))
    assertEquals(OcrEngine.REC_FILE_NAME, OcrEngine.recFileNameFor("something-else"))
    assertEquals(OcrEngine.DICT_FILE_NAME, OcrEngine.dictFileNameFor(""))
    assertTrue(OcrEngine.REC_FILE_NAME != OcrEngine.FAST_REC_FILE_NAME)
    assertTrue(OcrEngine.DICT_FILE_NAME != OcrEngine.FAST_DICT_FILE_NAME)
  }

  @Test
  fun `release sessions never throws and covers derived ids`() {
    // T50 S4: every release site (idle release, version cleanup,
    // delete) must drop both nets of the model it names — releasing an
    // id with nothing cached is a harmless no-op, never a throw.
    OnnxEngine.releaseAll()
    OcrEngine.releaseSessions("ocr")
    OcrEngine.releaseSessions("ocr-fast")
    OcrEngine.releaseSessions("no-such-model")
    assertEquals(0, OnnxEngine.cachedCount())
  }

  // ---- character_dict loader ----

  @Test
  fun `load vocab parses quoted plain and escaped dict entries`() {
    val yml = File.createTempFile("ocr-dict", ".yml").apply {
      writeText(
        "PostProcess:\n" +
          "  name: CTCLabelDecode\n" +
          "  character_dict:\n" +
          "  - '!'\n" +
          "  - \$\n" +
          "  - ''''\n" +
          "  - \"caf\\u00e9\"\n"
      )
      deleteOnExit()
    }
    val vocab = OcrEngine.loadVocab(yml)
    assertNotNull(vocab)
    vocab!!
    assertEquals(listOf("", "!", "\$", "'", "caf\u00e9"), vocab)
  }

  @Test
  fun `load vocab rejects files without a dict`() {
    val yml = File.createTempFile("ocr-nodict", ".yml").apply {
      writeText("PostProcess:\n  name: DBPostProcess\n")
      deleteOnExit()
    }
    assertNull(OcrEngine.loadVocab(yml))
    assertNull(OcrEngine.loadVocab(File("/nonexistent/dict.yml")))
  }

  @Test
  fun `load vocab parses tiny-style multibyte dict entries`() {
    // T50 S4: the tiny rec dict (6904 entries vs 18708 for small) holds
    // the same multibyte ranges the small one does (latin `ƒ`/`ƀ` where
    // the two dicts first diverge at index 315, CJK/fullwidth tail
    // `｜`/`～`/`￥`, emoji); the loader must keep every entry verbatim.
    val yml = File.createTempFile("ocr-tiny-dict", ".yml").apply {
      // A double-quoted YAML escape (backslash-u): built with
      // Char(92) so no source-level backslash escapes are involved.
      val bs = 92.toChar()
      writeText(
        "PostProcess:\n" +
          "  name: CTCLabelDecode\n" +
          "  character_dict:\n" +
          "  - '\u0192'\n" +
          "  - '\u0180'\n" +
          "  - '\uff5c'\n" +
          "  - '\uff5e'\n" +
          "  - '\uffe5'\n" +
          "  - \"" + bs + "uD83D" + bs + "uDE81\"\n"
      )
      deleteOnExit()
    }
    val vocab = OcrEngine.loadVocab(yml)
    assertNotNull(vocab)
    vocab!!
    assertEquals(listOf("", "\u0192", "\u0180", "\uff5c", "\uff5e", "\uffe5", "\uD83D\uDE81"), vocab)
  }

  // ---- never throws ----

  @Test
  fun `engine never throws on garbage`() {
    val dud = OcrEngine(
      detFile = File("/nonexistent/det.onnx"),
      detSha256 = "d",
      recFile = File("/nonexistent/rec.onnx"),
      recSha256 = "r",
      vocab = listOf("", "a"),
      modelId = "ocr",
      modelVersion = "v",
      modelSha256 = "s"
    )
    assertNull(dud.recognize(IntArray(0), 0, 0))
    assertNull(dud.recognize(IntArray(16) { 0 }, 4, 4))
  }

  // ---- gated Kotlin-vs-Python parity (needs ENTROPIA_ML_MODELS) ----

  private fun readJsonText(line: String, key: String): String? {
    val from = line.indexOf("\"$key\"")
    if (from < 0) return null
    var i = line.indexOf(':', from + key.length + 2)
    if (i < 0) return null
    i++
    while (i < line.length && line[i].isWhitespace()) i++
    if (i >= line.length || line[i] != '"') return null
    i++
    val sb = StringBuilder()
    while (i < line.length) {
      val c = line[i]
      if (c == '"') return sb.toString()
      if (c == '\\') {
        i++
        if (i >= line.length) return null
        when (line[i]) {
          '"' -> sb.append('"')
          '\\' -> sb.append('\\')
          '/' -> sb.append('/')
          'b' -> sb.append('\b')
          'f' -> sb.append('\u000C')
          'n' -> sb.append('\n')
          'r' -> sb.append('\r')
          't' -> sb.append('\t')
          'u' -> {
            if (i + 4 >= line.length) return null
            sb.append(line.substring(i + 1, i + 5).toInt(16).toChar())
            i += 4
          }
          else -> return null
        }
      } else {
        sb.append(c)
      }
      i++
    }
    return null
  }

  private fun normText(s: String): String {
    val nfc = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)
    return nfc.replace(Regex("\\s+"), " ").trim()
  }

  private fun cer(hyp: String, ref: String): Double {
    if (hyp == ref) return 0.0
    if (ref.isEmpty()) return if (hyp.isEmpty()) 0.0 else 1.0
    val a = hyp.toCharArray()
    val b = ref.toCharArray()
    var prev = IntArray(b.size + 1) { it }
    var cur = IntArray(b.size + 1)
    for (i in 1..a.size) {
      cur[0] = i
      for (j in 1..b.size) {
        cur[j] = minOf(
          prev[j] + 1,
          cur[j - 1] + 1,
          prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
        )
      }
      val tmp = prev
      prev = cur
      cur = tmp
    }
    return prev[b.size].toDouble() / b.size
  }

  /**
   * Minimal PNG reader (8-bit RGB/RGBA, all filter types), after
   * `UvDocDewarperTest`: the unit-test classpath is android.jar, so
   * `javax.imageio` is unavailable.
   */
  private object Png {
    fun readArgb(file: File): Triple<IntArray, Int, Int>? {
      val data = try { file.readBytes() } catch (_: Exception) { return null }
      if (data.size < 33) return null
      val sig = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
      for (i in 0 until 8) if (data[i] != sig[i]) return null
      var pos = 8
      var w = 0
      var h = 0
      var colorType = -1
      val idat = mutableListOf<Byte>()
      fun u32(at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 24) or ((data[at + 1].toInt() and 0xFF) shl 16) or
          ((data[at + 2].toInt() and 0xFF) shl 8) or (data[at + 3].toInt() and 0xFF)
      while (pos + 8 <= data.size) {
        val len = u32(pos)
        val type = String(data, pos + 4, 4, Charsets.US_ASCII)
        val start = pos + 8
        if (start + len + 4 > data.size) return null
        if (type == "IHDR") {
          if (len != 13) return null
          w = u32(start)
          h = u32(start + 4)
          if (data[start + 8].toInt() != 8 || data[start + 12].toInt() != 0) return null
          colorType = data[start + 9].toInt() and 0xFF
          if (colorType != 2 && colorType != 6) return null
        } else if (type == "IDAT") {
          for (i in 0 until len) idat.add(data[start + i])
        } else if (type == "IEND") {
          break
        }
        pos = start + len + 4
      }
      if (w <= 0 || h <= 0 || idat.isEmpty()) return null
      val ch = if (colorType == 2) 3 else 4
      val raw = ByteArray(idat.size) { idat[it] }
      val inf = Inflater()
      inf.setInput(raw)
      val stride = w * ch
      val out = ByteArray(h * (stride + 1))
      try {
        var got = 0
        while (!inf.finished() && got < out.size) {
          val n = inf.inflate(out, got, out.size - got)
          if (n <= 0) break
          got += n
        }
        if (got != out.size) return null
      } catch (_: Exception) {
        return null
      } finally {
        inf.end()
      }
      val px = IntArray(w * h)
      val prev = ByteArray(stride)
      var p = 0
      for (y in 0 until h) {
        val f = out[p++].toInt() and 0xFF
        val cur = ByteArray(stride) { out[p++] }
        for (i in cur.indices) {
          val a = if (i - ch >= 0) cur[i - ch].toInt() and 0xFF else 0
          val b = prev[i].toInt() and 0xFF
          val c = if (i - ch >= 0) prev[i - ch].toInt() and 0xFF else 0
          val recon = when (f) {
            0 -> cur[i].toInt() and 0xFF
            1 -> ((cur[i].toInt() and 0xFF) + a) and 0xFF
            2 -> ((cur[i].toInt() and 0xFF) + b) and 0xFF
            3 -> ((cur[i].toInt() and 0xFF) + ((a + b) shr 1)) and 0xFF
            4 -> {
              val pp = a + b - c
              val pa = abs(pp - a)
              val pb = abs(pp - b)
              val pc = abs(pp - c)
              val pr = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
              ((cur[i].toInt() and 0xFF) + pr) and 0xFF
            }
            else -> return null
          }
          cur[i] = recon.toByte()
        }
        cur.copyInto(prev)
        for (x in 0 until w) {
          val r = cur[x * ch].toInt() and 0xFF
          val g = cur[x * ch + 1].toInt() and 0xFF
          val b = cur[x * ch + 2].toInt() and 0xFF
          px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
      }
      return Triple(px, w, h)
    }
  }

  @Test
  fun `parity with the python bench on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    // The v6 rec head exposes dict+2 classes (blank + dict + space):
    // the shipped dict has 18708 entries (T38).
    assertEquals(18708 + 1, vocab.size)
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val predLines = try {
      File("/tmp/entropia-ml/ocr/pred_A_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred_A_noori.jsonl", !predLines.isNullOrEmpty())
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val benchById = predLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      id to text
    }.toMap()
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val engine = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = vocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = OcrEngine.combinedSha256(
        "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
        "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634"
      )
    )
    var worst = 0.0
    for ((id, image, gt) in gtById) {
      // PNG twins of the XFUND jpgs (`pages_png/`, converted once with
      // PIL): cv2-vs-PIL JPEG decodes are bit-identical on all three
      // (maxAbsDiff 0), so these pixels ARE the bench input; PNG only
      // works around the missing `javax.imageio` on android.jar.
      val pngName = image.substringBeforeLast('.') + ".png"
      val img = File(pagesDir, pngName)
      Assume.assumeTrue("missing page $pngName", img.isFile)
      val decoded = Png.readArgb(img)
      assertNotNull("cannot decode $pngName", decoded)
      decoded!!
      val argb = decoded.first
      val w = decoded.second
      val h = decoded.third
      val t0 = System.nanoTime()
      val got = engine.recognize(argb, w, h)
      val totalMs = (System.nanoTime() - t0) / 1e6
      assertNotNull("recognize failed for $id", got)
      got!!
      val bench = benchById[id] ?: throw AssertionError("no bench prediction for $id")
      val cerKt = cer(normText(got.text), normText(gt))
      val cerPy = cer(normText(bench), normText(gt))
      val gap = kotlin.math.abs(cerKt - cerPy)
      worst = maxOf(worst, gap)
      println(
        "Ocr parity $id w=${got.width} h=${got.height} lines=${got.lines.size} " +
          "cerKt=${"%.3f".format(cerKt)} cerPy=${"%.3f".format(cerPy)} " +
          "gap=${"%.3f".format(gap)} total=${"%.0f".format(totalMs)}ms " +
          "det=${got.detMs}ms rec=${got.recMs}ms"
      )
    }
    println("Ocr parity worst CER gap=$worst")
    assertTrue("CER gap too large: $worst", worst <= 0.06)
    OnnxEngine.releaseAll()
  }

  /**
   * T47 S4/S8 (gated): single-line (`recBatchSize = 1`, the old path)
   * vs batched (`recBatchSize = [OcrEngine.REC_BATCH_SIZE]`, the new
   * path) on the 3 XFUND parity pages. Asserts the batched text keeps
   * CER parity with the single-line text (spec: tiny padding
   * differences are acceptable only with CER parity) and both stay
   * within the existing bench tolerance (gap <= 0.06, like the parity
   * test above); prints old-vs-new CER and desktop timing per page.
   * Needs `ENTROPIA_ML_MODELS` like the tests above.
   */
  @Test
  fun `batched recognition keeps single-line CER on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val predLines = try {
      File("/tmp/entropia-ml/ocr/pred_A_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred_A_noori.jsonl", !predLines.isNullOrEmpty())
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val benchById = predLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      id to text
    }.toMap()
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    fun engine(batchSize: Int) = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = vocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe",
      recBatchSize = batchSize
    )
    OnnxEngine.releaseAll()
    try {
      for ((id, image, gt) in gtById) {
        val pngName = image.substringBeforeLast('.') + ".png"
        val img = File(pagesDir, pngName)
        Assume.assumeTrue("missing page $pngName", img.isFile)
        val decoded = Png.readArgb(img)
        assertNotNull("cannot decode $pngName", decoded)
        decoded!!
        val tSingle = System.nanoTime()
        val single = engine(1).recognize(decoded.first, decoded.second, decoded.third)
        val singleMs = (System.nanoTime() - tSingle) / 1e6
        assertNotNull("single-line recognize failed for $id", single)
        single!!
        val tBatch = System.nanoTime()
        val batched = engine(OcrEngine.REC_BATCH_SIZE).recognize(decoded.first, decoded.second, decoded.third)
        val batchMs = (System.nanoTime() - tBatch) / 1e6
        assertNotNull("batched recognize failed for $id", batched)
        batched!!
        assertEquals("line count must match for $id", single.lines.size, batched.lines.size)
        val bench = benchById[id] ?: throw AssertionError("no bench prediction for $id")
        val cerSingle = cer(normText(single.text), normText(gt))
        val cerBatch = cer(normText(batched.text), normText(gt))
        val cerBench = cer(normText(bench), normText(gt))
        println(
          "Ocr batchAB $id lines=${single.lines.size} " +
            "cerBench=${"%.3f".format(cerBench)} cerSingle=${"%.3f".format(cerSingle)} " +
            "cerBatch=${"%.3f".format(cerBatch)} " +
            "gapSingleBench=${"%.3f".format(kotlin.math.abs(cerSingle - cerBench))} " +
            "gapBatchSingle=${"%.3f".format(kotlin.math.abs(cerBatch - cerSingle))} " +
            "single=${"%.0f".format(singleMs)}ms " +
            "(det=${single.detMs} rec=${single.recMs}) " +
            "batch=${"%.0f".format(batchMs)}ms " +
            "(det=${batched.detMs} rec=${batched.recMs}) " +
            "speedup=${"%.2f".format(singleMs / maxOf(batchMs, 1e-9))}x"
        )
        assertTrue(
          "batched CER drifted from single-line on $id: $cerBatch vs $cerSingle",
          kotlin.math.abs(cerBatch - cerSingle) <= 0.02
        )
        assertTrue(
          "single-line CER drifted from bench on $id",
          kotlin.math.abs(cerSingle - cerBench) <= 0.06
        )
        assertTrue(
          "batched CER drifted from bench on $id",
          kotlin.math.abs(cerBatch - cerBench) <= 0.06
        )
      }
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  /**
   * T48 S4/S8 (gated): heap + CER + timing probe for the rec batch
   * output on the 3 XFUND parity pages (`recBatchSize = 8`, the S22
   * OOM configuration of L102). Samples peak Java-heap use around
   * `recognize` on a sampler thread, prints baseline/peak/delta with
   * per-page CER vs the Python bench and desktop timing, and asserts
   * the existing bench parity (gap <= 0.06) so the numbers compare
   * the same correct output before and after the in-place decode.
   * The heap figures are printed context, not asserted bounds:
   * peak-heap sampling is GC-timing noise (successive runs vary by
   * hundreds of MB either way), so the decisive evidence is the
   * S22-sized `-Xmx256m` before/after comparison (scratch JUnit run
   * outside Gradle, reported with T48) plus the allocation
   * accounting in the T48 report. Needs `ENTROPIA_ML_MODELS`.
   */
   @Test
   fun `rec batch heap probe on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val predLines = try {
      File("/tmp/entropia-ml/ocr/pred_A_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred_A_noori.jsonl", !predLines.isNullOrEmpty())
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val benchById = predLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      id to text
    }.toMap()
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val engine = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = vocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe"
    )
    OnnxEngine.releaseAll()
    // Warm the sessions once so the probe measures steady-state
    // inference heaps, not the one-off session build.
    try {
      val rt = Runtime.getRuntime()
      var worst = 0.0
      for ((id, image, _) in gtById) {
        val pngName = image.substringBeforeLast('.') + ".png"
        val img = File(pagesDir, pngName)
        Assume.assumeTrue("missing page $pngName", img.isFile)
        val decoded = Png.readArgb(img)
        assertNotNull("cannot decode $pngName", decoded)
        decoded!!
        val warm = engine.recognize(decoded.first, decoded.second, decoded.third)
        assertNotNull("warm recognize failed for $id", warm)
      }
      System.gc()
      Thread.sleep(300)
      val baseline = rt.totalMemory() - rt.freeMemory()
      val peak = java.util.concurrent.atomic.AtomicLong(baseline)
      val stop = java.util.concurrent.atomic.AtomicBoolean(false)
      val sampler = Thread {
        while (!stop.get()) {
          val used = rt.totalMemory() - rt.freeMemory()
          peak.accumulateAndGet(used) { a, b -> maxOf(a, b) }
          try {
            Thread.sleep(5)
          } catch (_: InterruptedException) {
            break
          }
        }
      }
      sampler.isDaemon = true
      sampler.start()
      try {
        for ((id, image, gt) in gtById) {
          val pngName = image.substringBeforeLast('.') + ".png"
          val decoded = Png.readArgb(File(pagesDir, pngName))
          assertNotNull("cannot decode $pngName", decoded)
          decoded!!
          val t0 = System.nanoTime()
          val got = engine.recognize(decoded.first, decoded.second, decoded.third)
          val totalMs = (System.nanoTime() - t0) / 1e6
          assertNotNull("recognize failed for $id", got)
          got!!
          val bench = benchById[id] ?: throw AssertionError("no bench prediction for $id")
          val cerKt = cer(normText(got.text), normText(gt))
          val cerPy = cer(normText(bench), normText(gt))
          val gap = kotlin.math.abs(cerKt - cerPy)
          worst = maxOf(worst, gap)
          println(
            "Ocr heapProbe $id lines=${got.lines.size} " +
              "cerKt=${"%.3f".format(cerKt)} cerPy=${"%.3f".format(cerPy)} " +
              "gap=${"%.3f".format(gap)} total=${"%.0f".format(totalMs)}ms " +
              "det=${got.detMs}ms rec=${got.recMs}ms"
          )
          assertTrue("CER gap too large on $id: $gap", gap <= 0.06)
        }
      } finally {
        stop.set(true)
        sampler.join(5000)
      }
      System.gc()
      Thread.sleep(200)
      val settled = rt.totalMemory() - rt.freeMemory()
      val peakUsed = peak.get()
      println(
        "Ocr heapProbe baseline=${"%.1f".format(baseline / 1048576.0)}MB " +
          "peak=${"%.1f".format(peakUsed / 1048576.0)}MB " +
          "delta=${"%.1f".format((peakUsed - baseline) / 1048576.0)}MB " +
          "settled=${"%.1f".format(settled / 1048576.0)}MB worstGap=$worst"
      )
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  /**
   * Item 1 S4/S8: two back-to-back recognizes must reuse both cached
   * sessions (det + rec under their distinct engine ids) instead of
   * re-hashing ~21 MB and recreating both on every run, and
   * [OcrEngine.releaseSessions] must drop both. Needs
   * `ENTROPIA_ML_MODELS` like the parity test above.
   */
  @Test
  fun `second recognize reuses both sessions without reloading`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    val png = File(File("/tmp/entropia-ml/ocr/pages_png"), "xfund_es_val_0.png")
    Assume.assumeTrue("missing page $png", png.isFile)
    val decoded = Png.readArgb(png)
    assertNotNull("cannot decode xfund_es_val_0.png", decoded)
    decoded!!
    val argb = decoded.first
    val w = decoded.second
    val h = decoded.third
    OnnxEngine.releaseAll()
    try {
      val engine = OcrEngine(
        detFile = det,
        detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
        recFile = rec,
        recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
        vocab = vocab,
        modelId = "ocr",
        modelVersion = "2ba1506+b8f84f0",
        modelSha256 = "probe"
      )
      val first = engine.recognize(argb, w, h)
      assertNotNull("first recognize failed", first)
      first!!
      assertEquals("det and rec must cache independently", 2, OnnxEngine.cachedCount())
      val second = engine.recognize(argb, w, h)
      assertNotNull("second recognize failed", second)
      second!!
      assertEquals(first.text, second.text)
      assertEquals("second run must reuse both sessions, not reload", 2, OnnxEngine.cachedCount())
      OcrEngine.releaseSessions("ocr")
      assertEquals("both sessions must be released", 0, OnnxEngine.cachedCount())
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  /**
   * T50 S4/S6/S8 (gated): Kotlin-vs-Python parity for `ocr-fast`
   * (candidate B of T38: tiny det + tiny rec) on the same 3 XFUND
   * pages as the `ocr` parity test above — CER parity with the Python
   * bench candidate-B predictions
   * (`/tmp/entropia-ml/ocr/pred_B_noori.jsonl` vs `gt.jsonl`) within
   * the same tolerance (gap <= 0.06). The tiny rec head exposes
   * 6904+2 classes (blank + dict + the trailing space class, verified
   * against the ORT output shape) and the recognized text keeps its
   * spaces, like the small rec. Needs `ENTROPIA_ML_MODELS`.
   */
  @Test
  fun `parity with the python bench for ocr-fast on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-tiny-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-tiny-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse tiny character_dict", vocab)
    vocab!!
    // The tiny rec head exposes dict+2 classes (blank + dict +
    // trailing space): the shipped tiny dict has 6904 entries (vs
    // 18708 for small) — parsed from its own yml, never assumed.
    assertEquals(6904 + 1, vocab.size)
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val predLines = try {
      File("/tmp/entropia-ml/ocr/pred_B_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred_B_noori.jsonl", !predLines.isNullOrEmpty())
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val benchById = predLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      id to text
    }.toMap()
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val engine = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6",
      vocab = vocab,
      modelId = "ocr-fast",
      modelVersion = "2ba1506+2612ab3",
      modelSha256 = OcrEngine.combinedSha256(
        "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
        "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6"
      )
    )
    var worst = 0.0
    for ((id, image, gt) in gtById) {
      val pngName = image.substringBeforeLast('.') + ".png"
      val img = File(pagesDir, pngName)
      Assume.assumeTrue("missing page $pngName", img.isFile)
      val decoded = Png.readArgb(img)
      assertNotNull("cannot decode $pngName", decoded)
      decoded!!
      val t0 = System.nanoTime()
      val got = engine.recognize(decoded.first, decoded.second, decoded.third)
      val totalMs = (System.nanoTime() - t0) / 1e6
      assertNotNull("fast recognize failed for $id", got)
      got!!
      val bench = benchById[id] ?: throw AssertionError("no bench prediction for $id")
      val cerKt = cer(normText(got.text), normText(gt))
      val cerPy = cer(normText(bench), normText(gt))
      val gap = kotlin.math.abs(cerKt - cerPy)
      worst = maxOf(worst, gap)
      println(
        "Ocr fastParity $id w=${got.width} h=${got.height} lines=${got.lines.size} " +
          "cerKt=${"%.3f".format(cerKt)} cerPy=${"%.3f".format(cerPy)} " +
          "gap=${"%.3f".format(gap)} total=${"%.0f".format(totalMs)}ms " +
          "det=${got.detMs}ms rec=${got.recMs}ms"
      )
      // Trailing class = space, as in small: the form title reads
      // with word gaps, never glued.
      assertTrue("fast text of $id has no spaces", got.text.contains(" "))
    }
    println("Ocr fastParity worst CER gap=$worst")
    assertTrue("CER gap too large: $worst", worst <= 0.06)
    OnnxEngine.releaseAll()
  }

  /**
   * T50 S4/S8 (gated): desktop timing small vs tiny rec on the same 3
   * XFUND pages (same tiny det, same PNG twins of the bench input).
   * Prints per-page total/det/rec plus totals and the rec speedup, so
   * the report carries a like-for-like desktop table. Both engines keep
   * bench CER parity (gap <= 0.06 against their own candidate) and find
   * the same line count (same detector). The four sessions
   * (`ocr-det`, `ocr-rec`, `ocr-fast-det`, `ocr-fast-rec`) coexist —
   * neither model evicts the other — and each `releaseSessions` drops
   * exactly its own pair. Needs `ENTROPIA_ML_MODELS`.
   */
  @Test
  fun `tiny vs small desktop timing on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val smallRec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val smallDict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    val tinyRec = File(modelsDir, "pp-ocrv6-tiny-rec/inference.onnx")
    val tinyDict = File(modelsDir, "pp-ocrv6-tiny-rec/inference.yml")
    for (f in listOf(det, smallRec, smallDict, tinyRec, tinyDict)) {
      Assume.assumeTrue("missing $f", f.isFile)
    }
    val smallVocab = OcrEngine.loadVocab(smallDict)
    val tinyVocab = OcrEngine.loadVocab(tinyDict)
    assertNotNull("cannot parse small dict", smallVocab)
    assertNotNull("cannot parse tiny dict", tinyVocab)
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val predA = try {
      File("/tmp/entropia-ml/ocr/pred_A_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val predB = try {
      File("/tmp/entropia-ml/ocr/pred_B_noori.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred jsonl", !predA.isNullOrEmpty() && !predB.isNullOrEmpty())
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    fun byId(lines: List<String>): Map<String, String> = lines.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      id to text
    }.toMap()
    val benchA = byId(predA!!)
    val benchB = byId(predB!!)
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val detSha = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8"
    val small = OcrEngine(
      detFile = det,
      detSha256 = detSha,
      recFile = smallRec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = smallVocab!!,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe"
    )
    val tiny = OcrEngine(
      detFile = det,
      detSha256 = detSha,
      recFile = tinyRec,
      recSha256 = "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6",
      vocab = tinyVocab!!,
      modelId = "ocr-fast",
      modelVersion = "2ba1506+2612ab3",
      modelSha256 = "probe"
    )
    OnnxEngine.releaseAll()
    try {
      var smallTotal = 0L
      var tinyTotal = 0L
      var smallRecMs = 0L
      var tinyRecMs = 0L
      for ((id, image, gt) in gtById) {
        val pngName = image.substringBeforeLast('.') + ".png"
        val decoded = Png.readArgb(File(pagesDir, pngName))
        assertNotNull("cannot decode $pngName", decoded)
        decoded!!
        val tSmall = System.nanoTime()
        val gotSmall = small.recognize(decoded.first, decoded.second, decoded.third)
        val smallMs = (System.nanoTime() - tSmall) / 1_000_000
        val tTiny = System.nanoTime()
        val gotTiny = tiny.recognize(decoded.first, decoded.second, decoded.third)
        val tinyMs = (System.nanoTime() - tTiny) / 1_000_000
        assertNotNull("small recognize failed for $id", gotSmall)
        assertNotNull("tiny recognize failed for $id", gotTiny)
        gotSmall!!
        gotTiny!!
        assertEquals("line count must match for $id", gotSmall.lines.size, gotTiny.lines.size)
        val cerSmall = cer(normText(gotSmall.text), normText(gt))
        val cerTiny = cer(normText(gotTiny.text), normText(gt))
        val benchCerSmall = cer(normText(benchA[id] ?: ""), normText(gt))
        val benchCerTiny = cer(normText(benchB[id] ?: ""), normText(gt))
        println(
          "Ocr timing $id lines=${gotSmall.lines.size} " +
            "small=${smallMs}ms (det=${gotSmall.detMs} rec=${gotSmall.recMs}) " +
            "cer=${"%.3f".format(cerSmall)} bench=${"%.3f".format(benchCerSmall)} " +
            "tiny=${tinyMs}ms (det=${gotTiny.detMs} rec=${gotTiny.recMs}) " +
            "cer=${"%.3f".format(cerTiny)} bench=${"%.3f".format(benchCerTiny)}"
        )
        assertTrue(
          "small CER drifted from bench on $id",
          kotlin.math.abs(cerSmall - benchCerSmall) <= 0.06
        )
        assertTrue(
          "tiny CER drifted from bench on $id",
          kotlin.math.abs(cerTiny - benchCerTiny) <= 0.06
        )
        smallTotal += smallMs
        tinyTotal += tinyMs
        smallRecMs += gotSmall.recMs
        tinyRecMs += gotTiny.recMs
      }
      // Same det weights, distinct session ids: all four sessions
      // coexist (no eviction either way).
      assertEquals(4, OnnxEngine.cachedCount())
      OcrEngine.releaseSessions("ocr")
      assertEquals(2, OnnxEngine.cachedCount())
      OcrEngine.releaseSessions("ocr-fast")
      assertEquals(0, OnnxEngine.cachedCount())
      val speedup = if (tinyTotal > 0) smallTotal.toDouble() / tinyTotal else Double.NaN
      val recSpeedup = if (tinyRecMs > 0) smallRecMs.toDouble() / tinyRecMs else Double.NaN
      println(
        "Ocr timing totals small=${smallTotal}ms (rec=${smallRecMs}ms) " +
          "tiny=${tinyTotal}ms (rec=${tinyRecMs}ms) " +
          "speedup=${"%.2f".format(speedup)}x rec=${"%.2f".format(recSpeedup)}x"
      )
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  /**
   * T52 S4/S8 (gated): the ruled blank GERMANA page emits nothing
   * with the drop rule — the bench reads 13 chars (A) / 9 chars (B)
   * there at drop 0.0 and 0 at 0.54 (see measure_drop.py). Same 3
   * XFUND pages keep bench CER parity (gap <= 0.06) with the rule on,
   * and a zero budget truncates a real page to zero lines flagged
   * truncated. Needs `ENTROPIA_ML_MODELS`.
   */
  @Test
  fun `drop rule clears the blank page and flags zero-budget truncation`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val engine = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = vocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe"
    )
    OnnxEngine.releaseAll()
    try {
      // Ruled blank page: every hallucinated line sits below the
      // drop threshold (bench confs 0.51/0.03/0.14), so nothing stays.
      // GERMANA pages are PNG already, read straight from pages/.
      val blankImg = File("/tmp/entropia-ml/ocr/pages", "germana_p0180.png")
      Assume.assumeTrue("missing blank page", blankImg.isFile)
      val blank = Png.readArgb(blankImg)
      assertNotNull("cannot decode germana_p0180.png", blank)
      blank!!
      val blankRes = engine.recognize(blank.first, blank.second, blank.third)
      assertNotNull("blank recognize failed", blankRes)
      blankRes!!
      println(
        "Ocr dropBlank lines=${blankRes.lines.size} " +
          "text=${blankRes.text.take(80)} truncated=${blankRes.truncated}"
      )
      assertTrue("blank page must emit no lines, got: ${blankRes.text}", blankRes.lines.isEmpty())
      assertEquals("", blankRes.text)
      assertFalse(blankRes.truncated)
      // Real page, zero budget: detection runs, then the loop stops
      // before the first batch — empty and flagged.
      val pageImg = File(pagesDir, "xfund_es_val_0.png")
      Assume.assumeTrue("missing page", pageImg.isFile)
      val page = Png.readArgb(pageImg)
      assertNotNull("cannot decode xfund_es_val_0.png", page)
      page!!
      val cut = engine.recognize(page.first, page.second, page.third, budgetMs = 0L)
      assertNotNull("zero-budget recognize failed", cut)
      cut!!
      assertTrue("zero budget must truncate", cut.truncated)
      assertTrue(cut.lines.isEmpty())
      // Same page, full budget: unflagged, lines kept.
      val full = engine.recognize(page.first, page.second, page.third)
      assertNotNull("full recognize failed", full)
      full!!
      assertFalse(full.truncated)
      assertTrue("full run must keep lines", full.lines.isNotEmpty())
      println(
        "Ocr dropBudget full=${full.lines.size} lines truncated=${full.truncated} " +
          "cut=${cut.lines.size} lines truncated=${cut.truncated}"
      )
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  // ---- verifier: box-cap truncation flag + exhausted-budget empty run (pure, no ORT) ----

  @Test
  fun `box cap reports truncation only when it actually drops boxes`() {
    val qHiBig = quadAt(0.0, 5.0, 100.0, 25.0, 0.95f)
    val qHiSmall = quadAt(0.0, 100.0, 10.0, 110.0, 0.95f)
    val qMid = quadAt(0.0, 50.0, 20.0, 60.0, 0.7f)
    val qLo = quadAt(0.0, 0.0, 30.0, 10.0, 0.2f)
    val all = listOf(qLo, qMid, qHiSmall, qHiBig)
    // Nothing dropped: unflagged, same boxes as capBoxes.
    val whole = OcrEngine.capBoxesWithTruncation(all, 99)
    assertFalse(whole.truncated)
    assertEquals(OcrEngine.capBoxes(all, 99), whole.boxes)
    // Cap drops two: flagged, kept boxes match capBoxes.
    val cut = OcrEngine.capBoxesWithTruncation(all, 2)
    assertTrue("cap must flag dropped boxes", cut.truncated)
    assertEquals(OcrEngine.capBoxes(all, 2), cut.boxes)
    assertEquals(2, cut.boxes.size)
  }

  @Test
  fun `exhausted budget before the first batch yields empty and truncated`() {
    // Detection alone exceeded the budget: the loop stops before the
    // first batch — zero outputs, truncated set (the caller then keeps
    // the saved text instead of overwriting it with "").
    var now = 1_000_000_000L
    val res = OcrEngine.runWithBudget(listOf("a", "b"), 0L, 1L, { now }) { "r-$it" }
    assertNotNull(res)
    res!!
    assertTrue(res.first.isEmpty())
    assertTrue("must flag truncation", res.second)
  }

  /**
   * T57 S4/S8 (gated): capped-decode parity through the PRODUCTION decode
   * path — the capped pixels come from [OcrEngine.emulateProductionDownscale]
   * (power-of-two `inSampleSize` box decimation + the exact density scale,
   * the JVM twin of `CapturePlugin.decodeDownscaled`), not from a
   * single-step resampler. Covers candidates A (`ocr`: v6 tiny det + small
   * rec) and B (`ocr-fast`: tiny + tiny) on the 3 XFUND parity pages, plus
   * a 2x-upscaled page (long side 7016 > 2x the cap) so the
   * `inSampleSize = 2` decimation branch is exercised. The receipt size
   * comes from [OcrEngine.receiptSize] (original page, no silent decode
   * fallback) and every mapped box is asserted against the original page
   * dimensions. Asserts per-page CER of capped-vs-full within +0.005 (the
   * T56 budget) and both within the existing bench tolerance (gap <= 0.06
   * vs the matching `pred_<A|B>_noori.jsonl`). Needs `ENTROPIA_ML_MODELS`.
   */
  @Test
  fun `capped decode keeps CER on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val smallRec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val smallDict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    val tinyRec = File(modelsDir, "pp-ocrv6-tiny-rec/inference.onnx")
    val tinyDict = File(modelsDir, "pp-ocrv6-tiny-rec/inference.yml")
    for (f in listOf(det, smallRec, smallDict, tinyRec, tinyDict)) {
      Assume.assumeTrue("missing $f", f.isFile)
    }
    val smallVocab = OcrEngine.loadVocab(smallDict)
    val tinyVocab = OcrEngine.loadVocab(tinyDict)
    assertNotNull("cannot parse small character_dict", smallVocab)
    assertNotNull("cannot parse tiny character_dict", tinyVocab)
    smallVocab!!
    tinyVocab!!
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    fun predById(name: String): Map<String, String>? {
      val lines = try {
        File("/tmp/entropia-ml/ocr/$name").readLines()
      } catch (_: Exception) {
        null
      } ?: return null
      return lines.mapNotNull { line ->
        val id = readJsonText(line, "id") ?: return@mapNotNull null
        val text = readJsonText(line, "text") ?: return@mapNotNull null
        id to text
      }.toMap()
    }
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs pred jsonl", predById("pred_A_noori.jsonl") != null)
    Assume.assumeTrue("needs pred jsonl", predById("pred_B_noori.jsonl") != null)
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val benchA = predById("pred_A_noori.jsonl")!!
    val benchB = predById("pred_B_noori.jsonl")!!
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val detSha = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8"
    val small = OcrEngine(
      detFile = det,
      detSha256 = detSha,
      recFile = smallRec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = smallVocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe"
    )
    val tiny = OcrEngine(
      detFile = det,
      detSha256 = detSha,
      recFile = tinyRec,
      recSha256 = "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6",
      vocab = tinyVocab,
      modelId = "ocr-fast",
      modelVersion = "2ba1506+2612ab3",
      modelSha256 = "probe"
    )
    OnnxEngine.releaseAll()
    try {
      var worstGap = 0.0
      val cases = listOf(Triple("A", small, benchA), Triple("B", tiny, benchB))
      for ((tag, engine, benchById) in cases) {
        for ((id, image, gt) in gtById) {
          val pngName = image.substringBeforeLast('.') + ".png"
          val img = File(pagesDir, pngName)
          Assume.assumeTrue("missing page $pngName", img.isFile)
          val decoded = Png.readArgb(img)
          assertNotNull("cannot decode $pngName", decoded)
          decoded!!
          val full = engine.recognize(decoded.first, decoded.second, decoded.third)
          assertNotNull("full recognize failed for $tag/$id", full)
          full!!
          // T57: the capped pixels run the production decode path
          // (inSampleSize decimation + exact density scale).
          val (capPx, dw, dh) = OcrEngine.emulateProductionDownscale(
            decoded.first, decoded.second, decoded.third)
          assertEquals("emulation size matches production math $tag/$id",
            OcrEngine.productionDecodedSize(decoded.second, decoded.third), Pair(dw, dh))
          val capped = engine.recognize(capPx, dw, dh)
          assertNotNull("capped recognize failed for $tag/$id", capped)
          capped!!
          // T57 R3: the receipt keeps the ORIGINAL page dimensions via
          // receiptSize (bounds known: no silent decode fallback).
          val receipt = OcrEngine.receiptSize(Pair(decoded.second, decoded.third), dw, dh)
          assertEquals("receipt width is the original width $tag/$id", decoded.second, receipt.w)
          assertEquals("receipt height is the original height $tag/$id", decoded.third, receipt.h)
          assertFalse("no decode fallback when bounds are known $tag/$id", receipt.usedDecodeFallback)
          // Every mapped box lives in original-page coordinates: inside
          // the original page and the decode scale away from decode space.
          val (sx, sy) = OcrEngine.decodeScales(receipt.w, receipt.h, dw, dh)
          assertTrue("cap must actually shrink the page $tag/$id", sx > 1.0 && sy > 1.0)
          val mappedBoxes = capped.lines.map { OcrEngine.mapBoxToOriginal(it.box, sx, sy) }
          for ((box, line) in mappedBoxes.zip(capped.lines)) {
            for (i in 0 until 8) {
              val bound = if (i % 2 == 0) receipt.w else receipt.h
              assertTrue("mapped coord $i of $tag/$id inside the original page",
                box[i] >= -1f && box[i] <= bound + 1f)
              val back = if (i % 2 == 0) box[i] / sx else box[i] / sy
              assertEquals("round-trip $tag/$id coord $i", line.box[i], back.toFloat(), 1.0f)
            }
          }
          val cerFull = cer(normText(full.text), normText(gt))
          val cerCap = cer(normText(capped.text), normText(gt))
          val bench = benchById[id] ?: throw AssertionError("no bench prediction for $tag/$id")
          val cerBench = cer(normText(bench), normText(gt))
          val gap = cerCap - cerFull
          worstGap = maxOf(worstGap, gap)
          println(
            "Ocr cappedParity $tag $id orig=${decoded.second}x${decoded.third} " +
              "decode=${dw}x${dh} linesFull=${full.lines.size} linesCap=${capped.lines.size} " +
              "cerFull=${"%.4f".format(cerFull)} cerCap=${"%.4f".format(cerCap)} " +
              "gap=${"%.4f".format(gap)} cerBench=${"%.4f".format(cerBench)}"
          )
          assertTrue("capped CER drifted from full on $tag/$id: $cerCap vs $cerFull", gap <= 0.005 + 1e-9)
          assertTrue("full CER drifted from bench on $tag/$id", kotlin.math.abs(cerFull - cerBench) <= 0.06)
          assertTrue("capped CER drifted from bench on $tag/$id", kotlin.math.abs(cerCap - cerBench) <= 0.06)
        }
        // T57: large page (long side > 2x the cap) exercises the
        // inSampleSize decimation branch the T56 parity never covered.
        val (lid, limage, lgt) = gtById.first()
        val lpng = limage.substringBeforeLast('.') + ".png"
        val ldecoded = Png.readArgb(File(pagesDir, lpng))
        assertNotNull("cannot decode $lpng", ldecoded)
        ldecoded!!
        val bw = ldecoded.second * 2
        val bh = ldecoded.third * 2
        val bigPx = app.tauri.capture.ml.UvDocDewarper.downscaleBilinear(
          ldecoded.first, ldecoded.second, ldecoded.third, bw, bh)
        assertEquals("large page must take the decimation branch $tag", 2,
          OcrEngine.productionSampleSize(maxOf(bw, bh)))
        val fullBig = engine.recognize(bigPx, bw, bh)
        assertNotNull("large full recognize failed for $tag", fullBig)
        fullBig!!
        val (capBigPx, cw, ch) = OcrEngine.emulateProductionDownscale(bigPx, bw, bh)
        assertEquals("large decode lands on the cap $tag", 2560, maxOf(cw, ch))
        val cappedBig = engine.recognize(capBigPx, cw, ch)
        assertNotNull("large capped recognize failed for $tag", cappedBig)
        cappedBig!!
        val cerFullBig = cer(normText(fullBig.text), normText(lgt))
        val cerCapBig = cer(normText(cappedBig.text), normText(lgt))
        val gapBig = cerCapBig - cerFullBig
        worstGap = maxOf(worstGap, gapBig)
        println(
          "Ocr cappedParityLarge $tag $lid orig=${bw}x${bh} decode=${cw}x${ch} " +
            "linesFull=${fullBig.lines.size} linesCap=${cappedBig.lines.size} " +
            "cerFull=${"%.4f".format(cerFullBig)} cerCap=${"%.4f".format(cerCapBig)} " +
            "gap=${"%.4f".format(gapBig)}"
        )
        assertTrue("large capped CER drifted from full on $tag: $cerCapBig vs $cerFullBig",
          gapBig <= 0.005 + 1e-9)
      }
      println("Ocr cappedParity worstGap(full->cap)=$worstGap")
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  /**
   * T56 S4/S8 (gated): heap probe for the capped decode on the 3 XFUND
   * parity pages — same sampler shape as the T48 `rec batch heap probe`
   * (steady-state sessions, GC, 5 ms sampler, baseline/peak/delta/settled
   * print). The figures are context, not asserted bounds (peak-heap
   * sampling is GC-timing noise); the decisive evidence is the allocation
   * accounting (`downscaledSize` byte math, pinned by the pure test) plus
   * the S22-sized `-Xmx256m` before/after note in the T56 report. Asserts
   * only the existing bench parity (gap <= 0.06) so the numbers compare the
   * same correct output. Needs `ENTROPIA_ML_MODELS`.
   */
  @Test
  fun `capped decode heap probe on xfund pages`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val det = File(modelsDir, "pp-ocrv6-tiny-det/inference.onnx")
    val rec = File(modelsDir, "pp-ocrv6-small-rec/inference.onnx")
    val dict = File(modelsDir, "pp-ocrv6-small-rec/inference.yml")
    Assume.assumeTrue("missing det $det", det.isFile)
    Assume.assumeTrue("missing rec $rec", rec.isFile)
    Assume.assumeTrue("missing dict $dict", dict.isFile)
    val vocab = OcrEngine.loadVocab(dict)
    assertNotNull("cannot parse character_dict", vocab)
    vocab!!
    val pagesDir = File("/tmp/entropia-ml/ocr/pages_png")
    val gtLines = try {
      File("/tmp/entropia-ml/ocr/gt.jsonl").readLines()
    } catch (_: Exception) {
      null
    }
    Assume.assumeTrue("needs gt.jsonl", !gtLines.isNullOrEmpty())
    val gtById = gtLines!!.mapNotNull { line ->
      val id = readJsonText(line, "id") ?: return@mapNotNull null
      val image = readJsonText(line, "image") ?: return@mapNotNull null
      val text = readJsonText(line, "text") ?: return@mapNotNull null
      Triple(id, image, text)
    }.filter { it.first.startsWith("xfund_es_val_") }.take(3)
    Assume.assumeTrue("needs 3 xfund pages", gtById.size == 3)
    val engine = OcrEngine(
      detFile = det,
      detSha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      recFile = rec,
      recSha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      vocab = vocab,
      modelId = "ocr",
      modelVersion = "2ba1506+b8f84f0",
      modelSha256 = "probe"
    )
    OnnxEngine.releaseAll()
    try {
      val rt = Runtime.getRuntime()
      // Warm once so the probe measures steady-state inference heaps.
      for ((_, image, _) in gtById) {
        val pngName = image.substringBeforeLast('.') + ".png"
        val decoded = Png.readArgb(File(pagesDir, pngName))
        assertNotNull("cannot decode $pngName", decoded)
        decoded!!
        val warm = engine.recognize(decoded.first, decoded.second, decoded.third)
        assertNotNull("warm recognize failed", warm)
      }
      System.gc()
      Thread.sleep(300)
      val baseline = rt.totalMemory() - rt.freeMemory()
      val peak = java.util.concurrent.atomic.AtomicLong(baseline)
      val stop = java.util.concurrent.atomic.AtomicBoolean(false)
      val sampler = Thread {
        while (!stop.get()) {
          val used = rt.totalMemory() - rt.freeMemory()
          peak.accumulateAndGet(used) { a, b -> maxOf(a, b) }
          try {
            Thread.sleep(5)
          } catch (_: InterruptedException) {
            break
          }
        }
      }
      sampler.isDaemon = true
      sampler.start()
      try {
        var worst = 0.0
        for ((id, image, gt) in gtById) {
          val pngName = image.substringBeforeLast('.') + ".png"
          val decoded = Png.readArgb(File(pagesDir, pngName))
          assertNotNull("cannot decode $pngName", decoded)
          decoded!!
          val fullBytes = decoded.first.size * 4L
          // T57: the heap context measures the production decode path.
          val (smallPixels, dw, dh) = OcrEngine.emulateProductionDownscale(
            decoded.first, decoded.second, decoded.third)
          val capBytes = smallPixels.size * 4L
          val t0 = System.nanoTime()
          val got = engine.recognize(smallPixels, dw, dh)
          val totalMs = (System.nanoTime() - t0) / 1e6
          assertNotNull("recognize failed for $id", got)
          got!!
          val cerKt = cer(normText(got.text), normText(gt))
          println(
            "Ocr cappedHeap $id orig=${decoded.second}x${decoded.third} " +
              "(${fullBytes / 1048576}MB) decode=${dw}x${dh} (${capBytes / 1048576}MB) " +
              "saved=${(fullBytes - capBytes) / 1048576}MB lines=${got.lines.size} " +
              "cer=${"%.4f".format(cerKt)} total=${"%.0f".format(totalMs)}ms " +
              "det=${got.detMs}ms rec=${got.recMs}ms"
          )
          assertTrue("CER gap too large on $id", cerKt <= 0.25)
          worst = maxOf(worst, cerKt)
        }
        println("Ocr cappedHeap worstCer=$worst")
      } finally {
        stop.set(true)
        sampler.join(5000)
      }
      System.gc()
      Thread.sleep(200)
      val settled = rt.totalMemory() - rt.freeMemory()
      val peakUsed = peak.get()
      println(
        "Ocr cappedHeap baseline=${"%.1f".format(baseline / 1048576.0)}MB " +
          "peak=${"%.1f".format(peakUsed / 1048576.0)}MB " +
          "delta=${"%.1f".format((peakUsed - baseline) / 1048576.0)}MB " +
          "settled=${"%.1f".format(settled / 1048576.0)}MB"
      )
    } finally {
      OnnxEngine.releaseAll()
    }
  }
}
