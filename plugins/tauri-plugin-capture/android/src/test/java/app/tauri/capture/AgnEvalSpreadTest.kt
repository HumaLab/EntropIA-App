package app.tauri.capture

import app.tauri.capture.ml.NeuralSettings
import java.io.File
import java.util.zip.Inflater
import org.junit.Assume
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue

/**
 * T13b S5/S6/S8: JVM measurement pin for the `agn1912_eval` ground-truth
 * set (50 archive photos with hand-verified page quads, whole physical
 * object, both pages + gutter as one quad for open books) through the
 * EXACT production entry ([AutoCorrect.correct] with
 * [NeuralSettings.parseCropLevel] + [AutoCorrect.CropPolicy.fromLevel],
 * detection + refine decodes like `CapturePlugin.decodeDownscaled`).
 *
 * The corner-model votes are the live desktop DocQuad guesses the eval
 * harness recorded (`prod_dq_quad`/`prod_dq_conf` in `classic/`), so no
 * ONNX session runs here. Skipped when the eval dir is absent (same
 * convention as `EvalHarnessTest` / `AutoCorrectFieldLevelsTest`); user
 * photos stay under /tmp and never enter the repo.
 *
 * Pins the shipped C1 containment rule on real data (field50 00004 =
 * agn1912 a2bed533, the measured fire: classic text-lock inside a
 * confident DQ): with the implementation the L3 decision applies the
 * outset DQ quad with source `model-containment` (before it, the
 * disagreement abstained).
 */
class AgnEvalSpreadTest {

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
      val idat = java.io.ByteArrayOutputStream()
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
          idat.write(data, start, len)
        } else if (type == "IEND") {
          break
        }
        pos = start + len + 4
      }
      if (w <= 0 || h <= 0 || idat.size() == 0) return null
      val ch = if (colorType == 2) 3 else 4
      val raw = idat.toByteArray()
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
      val pa = kotlin.math.abs(p - a)
      val pb = kotlin.math.abs(p - b)
      val pc = kotlin.math.abs(p - c)
      return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }
  }

  private data class Decoded(val pixels: IntArray, val w: Int, val h: Int, val stride: Int)

  private fun decodeDownsampled(file: File, longEdge: Int): Decoded? {
    val (argb, ow, oh) = Png.readArgb(file) ?: return null
    var sample = 1
    val longest = maxOf(ow, oh)
    while (longest / (sample * 2) >= longEdge) sample *= 2
    val w = (ow + sample - 1) / sample
    val h = (oh + sample - 1) / sample
    val out = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        out[y * w + x] = argb[(y * sample).coerceAtMost(oh - 1) * ow + (x * sample).coerceAtMost(ow - 1)]
      }
    }
    return Decoded(out, w, h, sample)
  }

  private fun numAfter(text: String, key: String): Double? {
    val i = text.indexOf("\"$key\"")
    if (i < 0) return null
    val colon = text.indexOf(':', i)
    if (colon < 0) return null
    val sub = text.substring(colon + 1, minOf(colon + 65, text.length)).trimStart()
    if (sub.startsWith("null")) return null
    return Regex("-?\\d+(?:\\.\\d+)?(?:[eE]-?\\d+)?").find(sub)?.value?.toDoubleOrNull()
  }

  private fun quadAfter(text: String, key: String): List<List<Double>>? {
    val i = text.indexOf("\"$key\"")
    if (i < 0) return null
    val colon = text.indexOf(':', i)
    if (colon < 0) return null
    val sub = text.substring(colon + 1, minOf(colon + 4097, text.length)).trimStart()
    if (sub.startsWith("null")) return null
    val open = sub.indexOf('[')
    if (open < 0) return null
    var depth = 0
    var end = open
    for (k in open until sub.length) {
      if (sub[k] == '[') depth++
      if (sub[k] == ']') {
        depth--
        if (depth == 0) {
          end = k
          break
        }
      }
    }
    val nums = Regex("-?\\d+(?:\\.\\d+)?(?:[eE]-?\\d+)?")
      .findAll(sub.substring(open, end + 1)).map { it.value.toDouble() }.toList()
    if (nums.size < 8) return null
    return listOf(
      listOf(nums[0], nums[1]),
      listOf(nums[2], nums[3]),
      listOf(nums[4], nums[5]),
      listOf(nums[6], nums[7])
    )
  }

  private fun dqModel(
    classicFile: File,
    detW: Int,
    detH: Int,
    stride: Int
  ): AutoCorrect.CornerModel? {
    val text = try {
      classicFile.readText()
    } catch (_: Exception) {
      return null
    }
    val dqPx = quadAfter(text, "prod_dq_quad") ?: return null
    val dqConf = numAfter(text, "prod_dq_conf") ?: return null
    val dqNorm = dqPx.map { (x, y) ->
      EditMath.NPoint(x / ((detW - 1) * stride), y / ((detH - 1) * stride))
    }
    return AutoCorrect.CornerModel { _, _, _ ->
      AutoCorrect.CornerGuess(dqNorm, dqConf, "docquadnet-256", "a72a7cf", "f0f2f52d")
    }
  }

  @Test
  fun `agn1912 crops real pages at every level through the production entry`() {
    val root = File("/tmp/entropia-ml/agn1912_eval")
    Assume.assumeTrue(
      "agn1912 set missing (/tmp/entropia-ml/agn1912_eval)",
      File(root, "images").isDirectory && File(root, "classic").isDirectory
    )
    val levels = listOf(1, 3, 5)
    val applied = mutableMapOf<Int, Int>()
    for (l in levels) applied[l] = 0
    var ran = 0
    val ids = File(root, "images").listFiles { f -> f.isFile && f.name.endsWith(".png") }
      ?.map { it.nameWithoutExtension }?.sorted().orEmpty()
    Assume.assumeTrue("no eval images in agn1912_eval", ids.isNotEmpty())
    for (id in ids) {
      val imgFile = File(File(root, "images"), "$id.png")
      val classicFile = File(File(root, "classic"), "$id.json")
      if (!classicFile.isFile) continue
      val det = decodeDownsampled(imgFile, AutoCorrect.MEASURE_LONG_EDGE) ?: continue
      val ref = decodeDownsampled(imgFile, AutoCorrect.REFINE_LONG_EDGE) ?: continue
      val model = dqModel(classicFile, det.w, det.h, det.stride)
      for (l in levels) {
        val policy = AutoCorrect.CropPolicy.fromLevel(
          NeuralSettings.parseCropLevel(l.toString())
        )
        val got = try {
          AutoCorrect.correct(
            det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h,
            null, model, policy
          )
        } catch (_: Exception) {
          continue
        }
        if (got.quad != null) applied[l] = applied[l]!! + 1
      }
      ran++
    }
    println("AgnEvalSpreadTest: ran=$ran applied=$applied")
    assertTrue("agn1912 must run images", ran > 0)
    for (l in levels) {
      assertTrue("agn1912 L$l must crop real pages", (applied[l] ?: 0) > 0)
    }
    assertTrue(
      "agn1912 L5 must crop at least as much as L1",
      (applied[5] ?: 0) >= (applied[1] ?: 0)
    )
  }

  @Test
  fun `containment fires on the measured text-lock photo at L3`() {
    // field50 00004 = agn1912 a2bed533 (same photo): classic text-lock
    // (cc 1.00) inside a confident DQ (0.76) with low agreement. C1
    // applies the outset DQ quad with source model-containment.
    val root = File("/tmp/entropia-ml/agn1912_eval")
    Assume.assumeTrue(
      "agn1912 set missing (/tmp/entropia-ml/agn1912_eval)",
      File(root, "images").isDirectory && File(root, "classic").isDirectory
    )
    val id = "a2bed533-9fdf-4702-8a1e-3ef1f4bd980c"
    val imgFile = File(File(root, "images"), "$id.png")
    val classicFile = File(File(root, "classic"), "$id.json")
    Assume.assumeTrue("a2bed533 classic recording missing", classicFile.isFile)
    val det = decodeDownsampled(imgFile, AutoCorrect.MEASURE_LONG_EDGE)
    Assume.assumeTrue("cannot decode a2bed533", det != null)
    det!!
    val ref = decodeDownsampled(imgFile, AutoCorrect.REFINE_LONG_EDGE)
    Assume.assumeTrue("cannot decode a2bed533 refine", ref != null)
    ref!!
    val model = dqModel(classicFile, det.w, det.h, det.stride)
    Assume.assumeTrue("no recorded DQ vote for a2bed533", model != null)
    val policy = AutoCorrect.CropPolicy.fromLevel(NeuralSettings.parseCropLevel("3"))
    val got = AutoCorrect.correct(
      det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h,
      null, model, policy
    )
    assertNotNull("C1 must apply on the measured containment fire", got.quad)
    assertEquals(AutoCorrect.CORNER_SOURCE_CONTAINMENT, got.cornerSource)
    assertTrue(got.cornerConsulted)
    assertTrue("containment trim must stay zero", got.trim.isZero())
    assertTrue("containment folded trim must stay zero", got.appliedTrim.isZero())
  }
}
