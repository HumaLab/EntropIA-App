package app.tauri.capture

import app.tauri.capture.ml.NeuralSettings
import java.io.File
import java.util.Locale
import java.util.zip.Inflater
import org.junit.Assume
import org.junit.Test
import org.junit.Assert.assertTrue

/**
 * 0.1.3 field reproduction (Galaxy S22 report: rotation applies, crop
 * never does at any level). Runs the EXACT production entry
 * ([AutoCorrect.correct] with [NeuralSettings.parseCropLevel] +
 * [AutoCorrect.CropPolicy.fromLevel], detection + refine decodes like
 * `CapturePlugin.decodeDownscaled`) over the real field photos
 * (`/tmp/entropia-ml/field50_eval` + `/tmp/entropia-ml/capturas_eval`)
 * at levels 1/3/5, counting applied crops and abstain reasons.
 *
 * The corner-model votes are the live desktop DocQuad guesses the eval
 * harness recorded (`prod_dq_quad`/`prod_dq_conf` in `<set>/classic/`),
 * so no ONNX session runs here: the policy under test is deterministic
 * given the guess, and the numerics match the harness exactly. Skipped
 * when the eval dirs are absent (like `EvalHarnessTest`).
 */
class AutoCorrectFieldLevelsTest {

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

  /** Same subsample semantics as `CapturePlugin.decodeDownscaled`. */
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

  @Test
  fun `field photos crop at every level through the production entry`() {
    val sets = listOf("field50_eval", "capturas_eval")
    val roots = sets.map { File("/tmp/entropia-ml/$it") }
    Assume.assumeTrue(
      "field sets missing (/tmp/entropia-ml/field50_eval, capturas_eval)",
      roots.all { File(it, "images").isDirectory && File(it, "classic").isDirectory }
    )
    val levels = listOf(1, 3, 5)
    // Applied + fallback counts per set per level; abstain reasons per level.
    val applied = mutableMapOf<String, MutableMap<Int, Int>>()
    val fallback = mutableMapOf<String, MutableMap<Int, Int>>()
    val reasons = mutableMapOf<Int, MutableMap<String, Int>>()
    for (l in levels) reasons[l] = mutableMapOf()
    var ran = 0
    for ((root, si) in roots.zip(sets)) {
      applied[si] = mutableMapOf()
      fallback[si] = mutableMapOf()
      for (l in levels) {
        applied[si]!![l] = 0
        fallback[si]!![l] = 0
      }
      val ids = File(root, "images").listFiles { f -> f.isFile && f.name.endsWith(".png") }
        ?.map { it.nameWithoutExtension }?.sorted().orEmpty()
      Assume.assumeTrue("no eval images in $si", ids.isNotEmpty())
      for (id in ids) {
        val imgFile = File(File(root, "images"), "$id.png")
        val classicFile = File(File(root, "classic"), "$id.json")
        if (!classicFile.isFile) continue
        val det = decodeDownsampled(imgFile, AutoCorrect.MEASURE_LONG_EDGE) ?: continue
        val ref = decodeDownsampled(imgFile, AutoCorrect.REFINE_LONG_EDGE) ?: continue
        val classicText = try {
          classicFile.readText()
        } catch (_: Exception) {
          continue
        }
        // Live DQ vote the harness recorded (original px -> detection norm).
        val dqPx = quadAfter(classicText, "prod_dq_quad")
        val dqConf = numAfter(classicText, "prod_dq_conf")
        val pw = numAfter(classicText, "det_w") // detection w, for stride check below
        if (pw == null || pw <= 0) continue
        // Stride from the harness decode (power of two over the full image).
        val stride = det.stride
        val dqNorm = if (dqPx != null && dqConf != null) {
          dqPx.map { (x, y) ->
            EditMath.NPoint(x / ((det.w - 1) * stride), y / ((det.h - 1) * stride))
          }
        } else {
          null
        }
        val dqGuess = if (dqNorm != null && dqConf != null) {
          AutoCorrect.CornerGuess(dqNorm, dqConf, "docquadnet-256", "a72a7cf", "f0f2f52d")
        } else {
          null
        }
        // Classic-only run: the reference quad + confidence for attribution.
        val classicRes = try {
          AutoCorrect.correct(det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h)
        } catch (_: Exception) {
          continue
        }
        for (level in levels) {
          // EXACT production policy: slider string -> level -> preset.
          val policy = AutoCorrect.CropPolicy.fromLevel(
            NeuralSettings.parseCropLevel(level.toString())
          )
          val model = if (dqGuess != null) {
            AutoCorrect.CornerModel { _, _, _ -> dqGuess }
          } else {
            null
          }
          val got = try {
            AutoCorrect.correct(
              det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h,
              null, model, policy
            )
          } catch (_: Exception) {
            continue
          }
          if (got.quad != null) {
            applied[si]!![level] = applied[si]!![level]!! + 1
            if (got.cornerOutsetPct == 0.0 && got.cornerSource != "none") {
              fallback[si]!![level] = fallback[si]!![level]!! + 1
            }
          } else {
            val reason = attribute(
              classicRes, dqGuess, policy, det.w, det.h, got
            )
            val r = reasons[level]!!
            r[reason] = (r[reason] ?: 0) + 1
          }
        }
        ran++
      }
    }
    println("AutoCorrectFieldLevelsTest: ran=$ran")
    for (si in sets) {
      for (l in levels) {
        println(
          "AutoCorrectFieldLevelsTest: $si L$l applied=${applied[si]!![l]} " +
            "fallback=${fallback[si]!![l]}"
        )
      }
    }
    for (l in levels) {
      println("AutoCorrectFieldLevelsTest: L$l abstain reasons=${reasons[l]}")
    }
    // The regression left large real pages at zero crops on every level;
    // the fallback must fire on real field geometry (RED before the fix).
    assertTrue(
      "field50 L3 must crop real pages (regression: zero crops)",
      (applied["field50_eval"]!![3] ?: 0) > 0
    )
    assertTrue(
      "field50 L3 fallback must fire on real large pages",
      (fallback["field50_eval"]!![3] ?: 0) > 0
    )
    assertTrue(
      "capturas L3 must crop real pages (regression: zero crops)",
      (applied["capturas_eval"]!![3] ?: 0) > 0
    )
    // Higher levels never crop less than L1 on the same inputs here: the
    // gates only loosen (L1 switches HI + rescue off) while L4/L5 only
    // tighten the outset, which now falls back instead of abstaining.
    for (si in sets) {
      assertTrue(
        "$si L5 must crop at least as much as L1 (fallback, no outset abstains)",
        (applied[si]!![5] ?: 0) >= (applied[si]!![1] ?: 0)
      )
    }
  }

  /**
   * Abstain attribution with the same pure helpers production uses.
   * Returns one of: no-classic-no-dq, rescue-below-threshold,
   * rescue-gate-fail, disagree, hull-fit-null, hull-gate-fail, unknown.
   */
  private fun attribute(
    classicRes: AutoCorrect.Result,
    dqGuess: AutoCorrect.CornerGuess?,
    policy: AutoCorrect.CropPolicy,
    w: Int,
    h: Int,
    got: AutoCorrect.Result
  ): String {
    val classicQuad = classicRes.quad
    if (classicQuad == null) {
      if (dqGuess == null) return "no-classic-no-dq"
      val t = policy.rescueThreshold ?: return "rescue-below-threshold"
      if (dqGuess.confidence < t) return "rescue-below-threshold"
      val rescued = AutoCorrect.rescueQuadFor(dqGuess.quad, w, h, policy.rescueOutsetPct)
      val fits = rescued != null &&
        AutoCorrect.acceptQuad(CornerDetect.SuggestResult(rescued, dqGuess.confidence))
      if (fits) return "unknown"
      val raw = AutoCorrect.rescueQuadFor(dqGuess.quad, w, h, 0.0)
      val rawFits = raw != null &&
        AutoCorrect.acceptQuad(CornerDetect.SuggestResult(raw, dqGuess.confidence))
      return if (rawFits) "unknown" else "rescue-gate-fail"
    }
    if (dqGuess == null) return "unknown"
    val iou = got.cornerAgreementIoU
    val agreeHi = policy.highAgreementIou != null && iou != null && iou >= policy.highAgreementIou
    val agreeStd = dqGuess.confidence >= policy.modelMinConf &&
      iou != null && iou >= policy.agreementIou
    if (!agreeHi && !agreeStd) return "disagree"
    val hull = AutoCorrect.hullQuadFor(classicQuad, dqGuess.quad)
    if (hull == null) return "hull-fit-null"
    val fitsHull = AutoCorrect.acceptQuad(CornerDetect.SuggestResult(hull, classicRes.confidence))
    return if (fitsHull) "unknown" else "hull-gate-fail"
  }
}
