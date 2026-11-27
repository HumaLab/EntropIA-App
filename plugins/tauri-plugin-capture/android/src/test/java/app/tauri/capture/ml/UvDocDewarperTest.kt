package app.tauri.capture.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.zip.Inflater
import kotlin.math.abs

/**
 * T12 B S5/S6: [UvDocDewarper] (UVDoc page dewarp, ADVANCED tier).
 *
 * Faithful Kotlin port of `scripts/uvdoc/run.py` (itself a port of
 * paddlex 3.7.2 `WarpRunnerPredictor` + `UVDocNet.forward`, Apache-2.0):
 * BGR/255 CHW batch (no resize, no mean/std), the ONNX output IS the
 * rectified image (`fetch_name_0`, same HxW as the input, values in
 * [0,1]), post = squeeze -> HWC -> *255 -> BGR2RGB -> uint8. The dewarp
 * input is the current derived page warp capped at 1600 px long side
 * (a native 12 MP frame would need ~1 GB); `pageMetricsLite`-style
 * estimation lives in [UvDocGate], used only for the suggestion chip.
 *
 * Ungated (pure JVM): pre/post math, the 1600 px cap, never-throws.
 * Gated on `ENTROPIA_ML_MODELS` (like `DocQuadDetectorTest`): Kotlin-vs-
 * Python parity on 3 eval warps from `/tmp/uvdoc_run/capturas_gt`
 * (mean abs pixel diff small vs the `run.py` PNGs, same dims) plus a
 * desktop latency/RAM probe at 1600 px (logged, not asserted: the S22
 * re-measures under T8).
 */
class UvDocDewarperTest {

  @Test
  fun `pre maps ARGB to BGR over 255 CHW`() {
    // 2x1: red, green. BGR order per the Python port (BGR/255 CHW).
    val px = intArrayOf(0xFFFF0000.toInt(), 0xFF00FF00.toInt())
    val pre = UvDocDewarper.uvdocPre(px, 2, 1)
    assertEquals(3 * 2 * 1, pre.size)
    // ch0 = B
    assertEquals(0.0f, pre[0], 1e-6f)
    assertEquals(0.0f, pre[1], 1e-6f)
    // ch1 = G
    assertEquals(0.0f, pre[2], 1e-6f)
    assertEquals(1.0f, pre[3], 1e-6f)
    // ch2 = R
    assertEquals(1.0f, pre[4], 1e-6f)
    assertEquals(0.0f, pre[5], 1e-6f)
  }

  @Test
  fun `post maps NCHW floats to ARGB uint8`() {
    // 1x2x1x2 output in [0,1], BGR channel order like the net emits.
    val data = floatArrayOf(
      0.0f, 1.0f, // B
      0.5f, 0.5f, // G
      1.0f, 0.0f // R
    )
    val out = UvDocDewarper.uvdocPost(data, 2, 1)
    assertEquals(2, out.size)
    // (B=0,G=0.5,R=1) -> #FF8040-ish; (B=1,G=0.5,R=0) -> #FF4080-ish.
    assertEquals(0xFFFF8000.toInt(), out[0])
    assertEquals(0xFF0080FF.toInt(), out[1])
  }

  @Test
  fun `cap keeps small warps, shrinks a 12 MP frame to 1600`() {
    assertEquals(Pair(968, 1352), UvDocDewarper.cappedSize(968, 1352))
    val (w, h) = UvDocDewarper.cappedSize(4000, 3000)
    assertEquals(1600, maxOf(w, h))
    assertEquals(1200, minOf(w, h))
  }

  @Test
  fun `dewarper never throws on garbage`() {
    val dud = UvDocDewarper(
      modelFile = File("/nonexistent/inference.onnx"),
      modelId = "uvdoc",
      modelVersion = "3bcf535",
      modelSha256 = "nope"
    )
    assertNull(dud.dewarp(IntArray(0), 0, 0))
    assertNull(dud.dewarp(IntArray(16) { 0 }, 4, 4))
  }

  // ---- gated Kotlin-vs-Python parity (needs ENTROPIA_ML_MODELS) ----

  private fun modelsDir(): File? {
    val base = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    if (base.isEmpty()) return null
    val weights = File(File(base), "uvdoc/inference.onnx")
    if (!weights.isFile) return null
    return weights
  }

  private fun readPngRgb(path: String): Triple<IntArray, Int, Int>? {
    return try {
      Png.readArgb(File(path))
    } catch (_: Exception) {
      null
    }
  }

  /** Minimal PNG reader (8-bit RGB/RGBA, all filter types), after `DocQuadDetectorTest`. */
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
  fun `parity with run-py on 3 eval warps`() {
    val weights = modelsDir()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS/uvdoc", weights != null && weights.isFile)
    val dewarper = UvDocDewarper(
      modelFile = weights!!,
      modelId = "uvdoc",
      modelVersion = "3bcf535",
      modelSha256 = "54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6"
    )
    val dir = File("/tmp/uvdoc_run/capturas_gt")
    Assume.assumeTrue("needs eval warps", dir.isDirectory)
    val ids = listOf("DSC00375", "DSC05188", "DSC05189")
    var worst = 0.0
    for (id in ids) {
      val warp = readPngRgb("$dir/${id}_warp.png")
      val want = readPngRgb("$dir/${id}_dewarped.png")
      Assume.assumeTrue("missing fixture $id", warp != null && want != null)
      warp!!
      want!!
      val t0 = System.nanoTime()
      val got = dewarper.dewarp(warp.first, warp.second, warp.third)
      val inferMs = (System.nanoTime() - t0) / 1e6
      assertNotNull("dewarp failed for $id", got)
      got!!
      assertEquals("width $id", want.second, got.w)
      assertEquals("height $id", want.third, got.h)
      var sum = 0.0
      for (i in want.first.indices) {
        val a = want.first[i]
        val b = got.pixels[i]
        sum += abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
          abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
          abs((a and 0xFF) - (b and 0xFF))
      }
      val mean = sum / (want.first.size * 3)
      worst = maxOf(worst, mean)
      println("UvDoc parity $id warp=${warp.second}x${warp.third} infer=${"%.0f".format(inferMs)}ms meanAbsDiff=${"%.3f".format(mean)}")
    }
    println("UvDoc parity worst meanAbsDiff=$worst")
    assertTrue("mean abs diff too large: $worst", worst < 8.0)
  }

  @Test
  fun `measures 1600px desktop latency and memory`() {
    // T12 S8 probe (gated, logged): the 1600 px cap path (`results.md`
    // §3 desktop estimate ~300 ms p50 ORT CPU). The S22 re-measures
    // under T8 before any default-on.
    val weights = modelsDir()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS/uvdoc", weights != null && weights.isFile)
    val dir = File("/tmp/uvdoc_run/capturas_gt")
    Assume.assumeTrue("needs eval warps", dir.isDirectory)
    val warp = readPngRgb("$dir/DSC05189_warp.png")
    Assume.assumeTrue("missing fixture", warp != null)
    warp!!
    val (uw, uh) = UvDocDewarper.cappedSize(warp.second * 2, warp.third * 2, UvDocDewarper.MAX_SIDE)
    val big = UvDocDewarper.downscaleBilinear(warp.first, warp.second, warp.third, uw, uh)
    val dewarper = UvDocDewarper(
      modelFile = weights!!,
      modelId = "uvdoc",
      modelVersion = "3bcf535",
      modelSha256 = "54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6"
    )
    // Warm-up (session load) then the measured run.
    assertNotNull(dewarper.dewarp(big, uw, uh))
    System.gc()
    val heapBefore = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024.0 * 1024.0)
    val t0 = System.nanoTime()
    val got = dewarper.dewarp(big, uw, uh)
    val inferMs = (System.nanoTime() - t0) / 1e6
    val heapAfter = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024.0 * 1024.0)
    assertNotNull(got)
    got!!
    assertEquals(uw, got.w)
    assertEquals(uh, got.h)
    println(
      "UvDoc 1600px probe input=${uw}x${uh} infer=${"%.0f".format(inferMs)}ms " +
        "heapBefore=${"%.0f".format(heapBefore)}MB heapAfter=${"%.0f".format(heapAfter)}MB"
    )
  }
}
