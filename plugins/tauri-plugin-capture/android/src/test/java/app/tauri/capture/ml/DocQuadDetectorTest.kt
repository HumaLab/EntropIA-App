package app.tauri.capture.ml

import app.tauri.capture.AutoCorrect
import app.tauri.capture.EditMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import java.util.zip.Inflater

/**
 * T5/T6 S2,S4-S6: [DocQuadDetector] tests (DocQuadNet-256, D6 revisited).
 *
 * Ungated (pure JVM): letterbox geometry, preprocessing placement,
 * subpixel refinement, agreement math and the corners-vs-mask path
 * choice. Gated on `ENTROPIA_ML_MODELS` (like
 * `DocOrientationClassifierTest`): Kotlin-vs-Python parity against
 * `scripts/ml-bench/run_neural.py` outputs over real photos from
 * `/tmp/entropia-ml/real_eval/images` and `/tmp/entropia-ml/hist_real`
 * (quad corners within ~0.5% of the diagonal, confidence within 0.02).
 */
class DocQuadDetectorTest {

  // ---- ungated preprocessing ----

  @Test
  fun `letterbox centers with fractional offsets`() {
    // 400x300: scale 0.64, resized 256x192, x fits, y gets 32px bars.
    val lb = DocQuadDetector.letterboxOf(400, 300)
    assertEquals(0.64, lb.scale, 1e-9)
    assertEquals(256, lb.sw)
    assertEquals(192, lb.sh)
    assertEquals(0.0, lb.ox, 1e-9)
    assertEquals(32.0, lb.oy, 1e-9)
    // Portrait: bars on x.
    val p = DocQuadDetector.letterboxOf(300, 400)
    assertEquals(192, p.sw)
    assertEquals(256, p.sh)
    assertEquals(32.0, p.ox, 1e-9)
    assertEquals(0.0, p.oy, 1e-9)
  }

  @Test
  fun `solid white maps to centered white on a black canvas`() {
    val w = 16
    val h = 8
    val white = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val (out, lb) = DocQuadDetector.preprocess(white, w, h)
    assertEquals(3 * 256 * 256, out.size)
    // 16x8 -> scale 16, resized 256x128, y offset 64.
    assertEquals(64.0, lb.oy, 1e-9)
    var sum = 0.0
    for (v in out) sum += v
    assertEquals(3.0 * 256 * 128, sum, 1e-2)
    // Top bar stays black.
    for (x in 0 until 256) assertEquals(0.0f, out[x])
    // Content rows are white in every plane.
    for (c in 0 until 3) {
      assertEquals(1.0f, out[c * 256 * 256 + 64 * 256], 1e-6f)
    }
  }

  @Test
  fun `channel order is RGB`() {
    val w = 8
    val h = 8
    val green = IntArray(w * h) { 0xFF00FF00.toInt() }
    val (out, _) = DocQuadDetector.preprocess(green, w, h)
    val plane = 256 * 256
    // Square image: no bars, every pixel green.
    assertEquals(0.0f, out[0], 1e-6f)
    assertEquals(1.0f, out[plane], 1e-6f)
    assertEquals(0.0f, out[2 * plane], 1e-6f)
  }

  // ---- ungated postprocessing math ----

  private fun heatWithPeaks(peaks: List<Triple<Int, Int, Int>>): FloatArray {
    val heat = FloatArray(4 * 64 * 64) { -10.0f }
    for ((c, x, y) in peaks) heat[c * 64 * 64 + y * 64 + x] = 10.0f
    return heat
  }

  @Test
  fun `refine5x5 recovers an isolated peak cell`() {
    val heat = heatWithPeaks(listOf(Triple(0, 10, 20)))
    val p = DocQuadDetector.refine5x5(heat, 0)
    // Parabolic fit on a symmetric peak: no shift.
    assertEquals(42.0, p[0], 1e-9)
    assertEquals(82.0, p[1], 1e-9)
  }

  @Test
  fun `clean square has zero geometry penalty`() {
    val q = listOf(
      doubleArrayOf(32.0, 32.0),
      doubleArrayOf(224.0, 32.0),
      doubleArrayOf(224.0, 224.0),
      doubleArrayOf(32.0, 224.0)
    )
    assertTrue(DocQuadDetector.isConvex(q))
    assertEquals(0.0, DocQuadDetector.quadPenaltyGeom(q), 1e-9)
    assertEquals(192.0 * 192.0, DocQuadDetector.areaAbs(q), 1e-6)
  }

  @Test
  fun `self intersecting quad is penalized`() {
    val bow = listOf(
      doubleArrayOf(32.0, 32.0),
      doubleArrayOf(224.0, 224.0),
      doubleArrayOf(224.0, 32.0),
      doubleArrayOf(32.0, 224.0)
    )
    assertTrue(DocQuadDetector.selfIntersects(bow))
    assertTrue(DocQuadDetector.quadPenaltyGeom(bow) >= 1e6)
  }

  @Test
  fun `canonicalV1 starts at the top-left`() {
    val shuffled = listOf(
      doubleArrayOf(224.0, 224.0),
      doubleArrayOf(32.0, 32.0),
      doubleArrayOf(224.0, 32.0),
      doubleArrayOf(32.0, 224.0)
    )
    val ordered = DocQuadDetector.canonicalV1(shuffled)
    assertEquals(32.0, ordered[0][0], 1e-9)
    assertEquals(32.0, ordered[0][1], 1e-9)
    assertEquals(224.0, ordered[1][0], 1e-9)
    assertEquals(224.0, ordered[2][1], 1e-9)
  }

  @Test
  fun `full mask agrees perfectly with the full quad`() {
    val full = listOf(
      doubleArrayOf(0.0, 0.0),
      doubleArrayOf(256.0, 0.0),
      doubleArrayOf(256.0, 256.0),
      doubleArrayOf(0.0, 256.0)
    )
    val mask = FloatArray(64 * 64) { 10.0f }
    assertEquals(1.0, DocQuadDetector.cornerMaskIou(full, mask), 1e-9)
    assertEquals(0.0, DocQuadDetector.maskDisagreement(full, mask), 1e-9)
  }

  @Test
  fun `sharp peaks are confident and not diffuse`() {
    val heat = heatWithPeaks(
      listOf(Triple(0, 10, 10), Triple(1, 50, 10), Triple(2, 50, 50), Triple(3, 10, 50))
    )
    assertTrue(DocQuadDetector.minPeakProb(heat) > 0.999)
    assertTrue(!DocQuadDetector.hasLowPeakMargin(heat))
  }

  @Test
  fun `flat heatmaps have no peak margin evidence either way`() {
    // All-equal heatmaps carry no peak at all (std = 0): not diffuse,
    // just empty. A checkerboard (±1, peak only 1 sigma above the mean)
    // is the genuinely diffuse shape the flag catches.
    val flat = FloatArray(4 * 64 * 64) { 0.0f }
    assertTrue(!DocQuadDetector.hasLowPeakMargin(flat))
    val diffuse = FloatArray(4 * 64 * 64) { i -> if ((i % 2) == 0) 1.0f else -1.0f }
    assertTrue(DocQuadDetector.hasLowPeakMargin(diffuse))
  }

  @Test
  fun `centered square mask picks corners with high confidence`() {
    // Peaks at the square corners (64-space), mask filled inside.
    val heat = heatWithPeaks(
      listOf(Triple(0, 16, 16), Triple(1, 48, 16), Triple(2, 48, 48), Triple(3, 16, 48))
    )
    val mask = FloatArray(64 * 64) { i ->
      val x = i % 64
      val y = i / 64
      if (x in 16..48 && y in 16..48) 10.0f else -10.0f
    }
    val lb = DocQuadDetector.letterboxOf(256, 256)
    val post = DocQuadDetector.postprocess(heat, mask, lb)
    assertEquals("CORNERS", post.source)
    assertTrue("conf ${post.confidence}", post.confidence > 0.9)
    assertTrue(!post.maskFallback)
    // Chosen corners land on the square (parabolic fit is exact here).
    val xs = post.chosen256.map { it[0] }.sorted()
    assertEquals(66.0, xs[0], 0.6)
    assertEquals(194.0, xs[3], 0.6)
  }

  @Test
  fun `empty mask falls back to corners`() {
    val heat = heatWithPeaks(
      listOf(Triple(0, 16, 16), Triple(1, 48, 16), Triple(2, 48, 48), Triple(3, 16, 48))
    )
    val mask = FloatArray(64 * 64) { -10.0f }
    val lb = DocQuadDetector.letterboxOf(256, 256)
    val post = DocQuadDetector.postprocess(heat, mask, lb)
    assertEquals("CORNERS", post.source)
    assertTrue(post.maskFallback)
  }

  @Test
  fun `predict never throws on garbage`() {
    val detector = DocQuadDetector(
      java.io.File("/nonexistent/model.ort"), "docquadnet-256", "v", "s"
    )
    assertNull(detector.predict(IntArray(0), 0, 0))
    assertNull(detector.predict(IntArray(16) { 0 }, 4, 4))
  }

  // ---- gated Kotlin-vs-Python parity (needs ENTROPIA_ML_MODELS) ----

  private object Png {
    fun readArgb(file: File): Triple<IntArray, Int, Int>? {
      val data: ByteArray
      try {
        data = file.readBytes()
      } catch (_: Exception) {
        return null
      }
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
          val a = cur[i].toInt() and 0xFF
          val b = prev[i].toInt() and 0xFF
          val left = if (i >= ch) cur[i - ch].toInt() and 0xFF else 0
          val upLeft = if (i >= ch) prev[i - ch].toInt() and 0xFF else 0
          val recon = when (f) {
            0 -> a
            1 -> a + left
            2 -> a + b
            3 -> a + ((left + b) shr 1)
            4 -> a + paeth(left, b, upLeft)
            else -> return null
          }
          cur[i] = recon.toByte()
        }
        for (x in 0 until w) {
          val r = cur[x * ch].toInt() and 0xFF
          val g = cur[x * ch + 1].toInt() and 0xFF
          val b = cur[x * ch + 2].toInt() and 0xFF
          px[y * w + x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
        }
        for (i in cur.indices) prev[i] = cur[i]
      }
      return Triple(px, w, h)
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
      val p = a + b - c
      val pa = abs(p - a)
      val pb = abs(p - b)
      val pc = abs(p - c)
      return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }
  }

  private fun readNeuralJson(file: File): Pair<List<Double>, Double>? {
    val t = try {
      file.readText()
    } catch (_: Exception) {
      return null
    }
    fun num(key: String): Double? {
      val i = t.indexOf("\"$key\"")
      if (i < 0) return null
      val m = Regex("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?")
        .find(t.substring(i, minOf(i + 64, t.length)))
      return m?.value?.toDouble()
    }
    val ci = t.indexOf("\"quad\"")
    if (ci < 0) return null
    val open = t.indexOf('[', ci)
    if (open < 0) return null
    var depth = 0
    var end = open
    for (i in open until t.length) {
      if (t[i] == '[') depth++
      if (t[i] == ']') {
        depth--
        if (depth == 0) {
          end = i
          break
        }
      }
    }
    val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(t.substring(open, end + 1))
      .map { it.value.toDouble() }.toList()
    if (nums.size < 8) return null
    return Pair(nums.take(8), num("confidence") ?: return null)
  }

  /**
   * Gated Kotlin-vs-Python parity (see class KDoc). Two tiers:
   * - conf >= 0.30: stable peaks, assert corners (0.5% of the diagonal)
   *   and confidence (0.02) — this covers the production regime
   *   (the P4 apply gate is conf >= 0.5) with margin.
   * - conf < 0.30: diffuse heatmaps whose argmax flips under float
   *   summation order (threading) on either side, so only the
   *   confidence has to agree (0.02). Production never acts there.
   */
  @Test
  fun `kotlin matches python on real photos`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    // T18 port parity stays pinned to the weights the recorded python
    // outputs were produced with (legacy `.ort`): the Kotlin port math
    // is unchanged by the v3 retrain, so same weights must still agree.
    // The catalogued `.onnx` contract is covered by `corner onnx loads...` below.
    val spec = ModelCatalog.legacyCorner
    val fileName = spec.files.single().name
    val file = File(File(modelsDir), "docquadnet-256/$fileName")
    Assume.assumeTrue("missing $file", file.isFile)
    val sha = spec.files.firstOrNull()?.sha256 ?: ""
    Assume.assumeTrue("catalog entry has no sha256", sha.isNotBlank())
    val detector = DocQuadDetector(file, spec.id, spec.version, sha)
    var ranStrict = 0
    var ranConf = 0
    var worstCorner = 0.0
    var worstConf = 0.0
    // (set, id): strict corner parity on stable peaks, confidence-only
    // on diffuse ones (incl. a MASK-source pick, h09, for path variety).
    val picks = listOf(
      Triple("real_eval", "doc-20261124-211746-002", true),
      Triple("real_eval", "doc-20261124-211751-003", true),
      Triple("real_eval", "doc-20261124-224303-001", true),
      Triple("real_eval", "doc-20261124-224316-002", true),
      Triple("hist_real", "h12", true),
      Triple("hist_real", "h15", true),
      Triple("hist_real", "h22", true),
      Triple("hist_real", "h23", true),
      Triple("hist_real", "h05", false),
      Triple("hist_real", "h09", false),
      Triple("real_eval", "photo-20261125-011744-0c061567", false)
    )
    for ((set, id, strict) in picks) {
      val png = File("/tmp/entropia-ml/$set/images/$id.png")
      val neu = File("/tmp/entropia-ml/$set/neural/$id.json")
      Assume.assumeTrue("missing $png", png.isFile)
      Assume.assumeTrue("missing $neu", neu.isFile)
      val (argb, w, h) = Png.readArgb(png) ?: continue
      val guess = detector.predict(argb, w, h)
      assertNotNull("null guess for $id", guess)
      guess!!
      val (pyQuad, pyConf) = readNeuralJson(neu) ?: continue
      val dc = abs(guess.confidence - pyConf)
      worstConf = maxOf(worstConf, dc)
      if (strict) {
        Assume.assumeTrue("$id python conf $pyConf too low for strict parity", pyConf >= 0.30)
        val diag = sqrt((w * w + h * h).toDouble())
        var worst = 0.0
        for (k in 0 until 4) {
          val kx = guess.quad[k].x * (w - 1)
          val ky = guess.quad[k].y * (h - 1)
          val dx = kx - pyQuad[k * 2]
          val dy = ky - pyQuad[k * 2 + 1]
          worst = maxOf(worst, sqrt(dx * dx + dy * dy) / diag)
        }
        println("DocQuadDetectorTest: $set/$id cornerErr=${"%.4f".format(worst)} confErr=${"%.4f".format(dc)}")
        worstCorner = maxOf(worstCorner, worst)
        assertTrue("$id: corner error $worst exceeds 0.5% of diagonal", worst <= 0.005)
        ranStrict++
      } else {
        println("DocQuadDetectorTest: $set/$id confOnly confErr=${"%.4f".format(dc)} (pyConf=$pyConf)")
        ranConf++
      }
      assertTrue("$id: confidence error $dc exceeds 0.02", dc <= 0.02)
    }
    println("DocQuadDetectorTest: parity over $ranStrict strict + $ranConf conf-only images (worst corner $worstCorner, worst conf $worstConf)")
    assertTrue("no strict parity images ran", ranStrict >= 4)
  }

  /**
   * T25 S4: the catalogued corner `.onnx` weights (v4) load through the
   * shared `OnnxEngine` session path (same I/O contract as the previous
   * revisions: input `input` [1,3,256,256], outputs `corner_heatmaps`
   * [1,4,64,64] and `mask_logits` [1,1,64,64]). Gated on
   * `ENTROPIA_ML_MODELS` pointing at a dir copy with the catalogued
   * corner file (see `/tmp/entropia-ml/models_v4`). Zeros must produce
   * both tensors with the contracted shapes (no extension or
   * session-option assumptions).
   */
  @Test
  fun `corner onnx loads and returns both contracted tensors`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val spec = ModelCatalog.byId("docquadnet-256")
    Assume.assumeTrue("docquadnet-256 missing from the catalog", spec != null)
    spec!!
    val fileName = spec.files.single().name
    Assume.assumeTrue("catalog corner file must be .onnx", fileName.endsWith(".onnx"))
    val file = File(File(modelsDir), "docquadnet-256/$fileName")
    Assume.assumeTrue("missing $file", file.isFile)
    val sha = spec.files.single().sha256
    OnnxEngine.releaseAll()
    try {
      val out = OnnxEngine.infer(
        modelId = "docquadnet-256-load",
        modelFile = file,
        expectedSha256 = sha,
        inputs = listOf(
          OnnxEngine.TensorInput(
            DocQuadDetector.INPUT_NAME,
            FloatArray(3 * 256 * 256),
            longArrayOf(1L, 3L, 256L, 256L)
          )
        ),
        outputNames = listOf(DocQuadDetector.OUTPUT_HEAT, DocQuadDetector.OUTPUT_MASK)
      )
      assertTrue("expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
      val tensors = (out as OnnxEngine.Outcome.Ok).value
      assertEquals(2, tensors.size)
      assertEquals(4 * 64 * 64, tensors[0].data.size)
      assertEquals(64 * 64, tensors[1].data.size)
      println("DocQuadDetectorTest: corner onnx load ok (${file.name}, ${file.length()} B)")
    } finally {
      OnnxEngine.release("docquadnet-256-load")
      OnnxEngine.releaseAll()
    }
  }
}
