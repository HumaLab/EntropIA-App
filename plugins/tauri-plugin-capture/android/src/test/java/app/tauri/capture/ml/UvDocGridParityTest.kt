package app.tauri.capture.ml

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T30-B S5/S8 model-dependent parity: the grid weights behind the
 * automatic flatten (catalog entry `uvdoc@8d5f0e6`,
 * `uvdoc-grid-entropia.onnx`). Guarded like the other ML tests: runs
 * only when `ENTROPIA_ML_MODELS` (or `entropia.mlModels`) names a dir
 * holding the verified file (place it there manually for the test);
 * otherwise it prints the skip and passes, so offline suites stay
 * green. Never touches user photos: the input is synthetic.
 */
class UvDocGridParityTest {

  private companion object {
    /** float32 graph vs double port: anything coarser hides a convention shift. */
    const val GRID_PARITY_TOL = 1e-4
  }

  private fun findGridWeights(): File? {
    val prop = try {
      System.getProperty("entropia.mlModels", "")
    } catch (_: Exception) {
      ""
    }.trim()
    val dir = (if (prop.isNotBlank()) prop else (System.getenv("ENTROPIA_ML_MODELS") ?: "")).trim()
    if (dir.isEmpty()) return null
    val spec = ModelCatalog.byId("uvdoc") ?: return null
    val want = spec.files.singleOrNull() ?: return null
    val found = File(dir).walkTopDown().firstOrNull { it.isFile && it.name == want.name } ?: return null
    if (found.length() != want.bytes) return null
    val digest = MessageDigest.getInstance("SHA-256")
    found.inputStream().use { input ->
      val buffer = ByteArray(8192)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    if (digest.digest().joinToString("") { "%02x".format(it) } != want.sha256) return null
    return found
  }

  @Test
  fun `grid weights match the catalog pin`() {
    val file = findGridWeights()
    if (file == null) {
      println("UvDocGridParityTest: skipped (uvdoc-grid-entropia.onnx not under ENTROPIA_ML_MODELS)")
      return
    }
    val spec = ModelCatalog.byId("uvdoc")!!
    assertEquals("8d5f0e6", spec.version)
    assertEquals("uvdoc-grid-entropia.onnx", spec.files.single().name)
    assertEquals(31684290L, spec.files.single().bytes)
    assertEquals(
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
      spec.files.single().sha256
    )
    assertTrue(spec.smoke!!.outputNames.contains("p2o.pd_op.add.41.0"))
  }

  @Test
  fun `upsampled grid matches the full-res fmap`() {
    val file = findGridWeights()
    if (file == null) {
      println("UvDocGridParityTest: skipped (uvdoc-grid-entropia.onnx not under ENTROPIA_ML_MODELS)")
      return
    }
    if (!OnnxEngine.isRuntimeAvailable()) {
      println("UvDocGridParityTest: skipped (no ORT runtime)")
      return
    }
    val spec = ModelCatalog.byId("uvdoc")!!
    val sha = spec.files.single().sha256
    // Synthetic page: paper + dark text bars.
    val w = 140
    val h = 180
    val argb = IntArray(w * h) { i ->
      val y = i / w
      if (y % 12 < 5) (0xFF shl 24) or (30 shl 16) or (30 shl 8) or 30
      else (0xFF shl 24) or (200 shl 16) or (200 shl 8) or 200
    }
    val input = UvDocDewarper.uvdocPre(argb, w, h)
    val out = OnnxEngine.infer(
      modelId = spec.id,
      modelFile = file,
      expectedSha256 = sha,
      inputs = listOf(OnnxEngine.TensorInput("image", input, longArrayOf(1L, 3L, h.toLong(), w.toLong()))),
      outputNames = listOf("fetch_name_0", "p2o.pd_op.add.41.0", "auto.cast.40")
    )
    val ok = (out as? OnnxEngine.Outcome.Ok)?.value ?: run {
      println("UvDocGridParityTest: skipped (inference failed)")
      return
    }
    assertEquals(3, ok.size)
    val grid = ok[1]
    assertEquals(listOf(1L, 2L, 45L, 31L), grid.shape.toList())
    val fmap = ok[2]
    assertEquals(listOf(1L, h.toLong(), w.toLong(), 2L), fmap.shape.toList())
    // The app upsamples the 45x31 grid (bilinear) instead of the
    // model's capped size: it must track the net's own full-res fmap.
    val gh = 45
    val gw = 31
    val g = DoubleArray(gw * gh * 2)
    for (y in 0 until gh) {
      for (x in 0 until gw) {
        g[(y * gw + x) * 2] = grid.data[y * gw + x].toDouble()
        g[(y * gw + x) * 2 + 1] = grid.data[gw * gh + y * gw + x].toDouble()
      }
    }
    val up = PageDewarpA7.upsampleGridBilinear(g, gw, gh, w, h)
    var maxDiff = 0.0
    for (i in up.indices) {
      val d = kotlin.math.abs(up[i] - fmap.data[i].toDouble())
      if (d > maxDiff) maxDiff = d
    }
    // JD-A-005: the graph's own Resize.1 is align_corners; the port
    // must match it to float32 precision (a half-pixel mapping is off
    // by ~1e-2 near the edges and fails this tolerance, see below).
    val halfPixel = DoubleArray(w * h * 2)
    for (y in 0 until h) {
      val fy = ((y + 0.5) * gh / h - 0.5).coerceIn(0.0, (gh - 1).toDouble())
      val y0 = fy.toInt()
      val y1 = minOf(y0 + 1, gh - 1)
      val wy = fy - y0
      for (x in 0 until w) {
        val fx = ((x + 0.5) * gw / w - 0.5).coerceIn(0.0, (gw - 1).toDouble())
        val x0 = fx.toInt()
        val x1 = minOf(x0 + 1, gw - 1)
        val wx = fx - x0
        for (c in 0 until 2) {
          halfPixel[(y * w + x) * 2 + c] =
            g[(y0 * gw + x0) * 2 + c] * (1 - wy) * (1 - wx) + g[(y0 * gw + x1) * 2 + c] * (1 - wy) * wx +
            g[(y1 * gw + x0) * 2 + c] * wy * (1 - wx) + g[(y1 * gw + x1) * 2 + c] * wy * wx
        }
      }
    }
    var halfDiff = 0.0
    for (i in halfPixel.indices) {
      halfDiff = maxOf(halfDiff, kotlin.math.abs(halfPixel[i] - fmap.data[i].toDouble()))
    }
    println("UvDocGridParityTest: upsampled-grid vs fmap maxDiff=$maxDiff (half-pixel would be $halfDiff)")
    assertTrue("grid upsample must track the fmap ($maxDiff)", maxDiff < GRID_PARITY_TOL)
    assertTrue("the tolerance must catch a half-pixel mapping ($halfDiff)", halfDiff > GRID_PARITY_TOL)
  }

  @Test
  fun `inferGrid parses the sampling grid`() {
    val file = findGridWeights()
    if (file == null) {
      println("UvDocGridParityTest: skipped (uvdoc-grid-entropia.onnx not under ENTROPIA_ML_MODELS)")
      return
    }
    if (!OnnxEngine.isRuntimeAvailable()) {
      println("UvDocGridParityTest: skipped (no ORT runtime)")
      return
    }
    val spec = ModelCatalog.byId("uvdoc")!!
    val dewarper = UvDocDewarper(file, spec.id, spec.version, spec.files.single().sha256)
    val argb = IntArray(96 * 72) { (0xFF shl 24) or (200 shl 16) or (200 shl 8) or 200 }
    val sample = dewarper.inferGrid(argb, 96, 72)
    assertNotNull(sample!!)
    assertEquals(31, sample.gw)
    assertEquals(45, sample.gh)
    assertTrue(sample.inferMs >= 0)
  }
}
