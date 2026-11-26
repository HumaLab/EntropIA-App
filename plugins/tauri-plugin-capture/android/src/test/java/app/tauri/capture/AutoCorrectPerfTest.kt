package app.tauri.capture

import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.zip.Inflater

/**
 * Latency profiler for the classic pipeline (test-only instrumentation;
 * production code paths are untouched).
 *
 * Gated by `entropia.perfDirs` (comma-separated eval dirs, each with an
 * `images` dir of PNGs like [EvalHarnessTest]) or the
 * `ENTROPIA_PERF_DIRS` env var; defaults to the four known sets under
 * `/tmp/entropia-ml`. Skipped when no directory with PNGs exists, so the
 * normal suite stays green.
 *
 * For every image it times each stage of [AutoCorrect.correct] in
 * production order (PaperRegion, CornerDetect fallback, EdgeRefine,
 * warp 800, warp 1600, PageOrientation, rotate, skew, trim, skin) plus
 * the end-to-end `correct()` call, and prints per-image rows plus a
 * per-stage mean/p50 summary to stdout (captured in the JUnit XML).
 * No assertions on latency: this is measurement, not a gate.
 */
class AutoCorrectPerfTest {

  private data class Decoded(val pixels: IntArray, val w: Int, val h: Int, val stride: Int)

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
      val inf = Inflater()
      inf.setInput(ByteArray(idat.size) { idat[it] })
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

  private fun ms(ns: Long): Double = ns / 1e6

  private fun percentile(sorted: List<Double>, p: Double): Double {
    if (sorted.isEmpty()) return Double.NaN
    val idx = (kotlin.math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)
    return sorted[idx]
  }

  @Test
  fun profileStages() {
    val prop = System.getProperty("entropia.perfDirs", "")
    val env = System.getenv("ENTROPIA_PERF_DIRS") ?: ""
    val raw = (if (prop.isNotBlank()) prop else env).trim()
    val dirs = if (raw.isBlank()) {
      listOf(
        "/tmp/entropia-ml/real_eval",
        "/tmp/entropia-ml/hist_real",
        "/tmp/entropia-ml/p33_eval",
        "/tmp/entropia-ml/eval"
      ).map(::File).filter { File(it, "images").isDirectory }
    } else {
      raw.split(",").map { File(it.trim()) }.filter { it.isDirectory }
    }
    Assume.assumeTrue("AutoCorrectPerfTest needs eval dirs with images/*.png", dirs.isNotEmpty())
    val images = dirs.flatMap { d ->
      val img = File(d, "images")
      (img.listFiles { f -> f.isFile && f.name.endsWith(".png") }?.sortedBy { it.name } ?: emptyList())
        .map { d.name to it }
    }
    Assume.assumeTrue("no PNG images found", images.isNotEmpty())

    val stages = listOf(
      "paper", "suggest", "refine", "warp800", "warp1600",
      "orient", "rotate", "skew", "trim", "skin", "total"
    )
    val acc = stages.associateWith { mutableListOf<Double>() }
    var quads = 0
    println("PERF-BEGIN images=${images.size}")
    for ((set, file) in images) {
      val det = decodeDownsampled(file, AutoCorrect.MEASURE_LONG_EDGE) ?: continue
      val ref = decodeDownsampled(file, AutoCorrect.REFINE_LONG_EDGE) ?: continue
      val row = mutableMapOf<String, Double>()
      var t = System.nanoTime()
      val paper = try {
        PaperRegion.detect(det.pixels, det.w, det.h)
      } catch (_: Exception) {
        null
      }
      row["paper"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      // Fallback path, timed even when paper hit (cold-path cost);
      // the result feeds useQuad exactly like correct() below.
      val suggestResult = try {
        CornerDetect.suggest(det.pixels, det.w, det.h)
      } catch (_: Exception) {
        null
      }
      row["suggest"] = ms(System.nanoTime() - t)
      val paperQuad = paper?.takeIf { AutoCorrect.acceptQuad(it) }?.quad
      var useQuad = paperQuad
      t = System.nanoTime()
      val refined = if (paperQuad != null) {
        try {
          EdgeRefine.refine(ref.pixels, ref.w, ref.h, paperQuad)
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      row["refine"] = ms(System.nanoTime() - t)
      // Mirror correct(): a gated-out refinement falls back to the
      // coarse quad (paperConsistent is a no-op with null focal), and
      // with no paper quad the CornerDetect fallback decides.
      val gated = if (refined != null) {
        try {
          refined.takeIf { AutoCorrect.acceptQuad(CornerDetect.SuggestResult(it, paper?.confidence ?: 0.0)) }
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      useQuad = gated ?: paperQuad
      if (useQuad == null) {
        useQuad = try {
          suggestResult?.takeIf { AutoCorrect.acceptQuad(it) }?.quad
        } catch (_: Exception) {
          null
        }
      }
      t = System.nanoTime()
      val warped = if (useQuad != null) {
        try {
          AutoCorrect.warpQuad(ref.pixels, ref.w, ref.h, useQuad, null)
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      row["warp800"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      val orientWarped = if (useQuad != null) {
        try {
          AutoCorrect.warpQuad(ref.pixels, ref.w, ref.h, useQuad, null, PageOrientation.ORIENTATION_LONG_EDGE)
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      row["warp1600"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      val orientInput = orientWarped ?: warped
      if (orientInput != null && useQuad != null) {
        try {
          PageOrientation.estimate(orientInput.pixels, orientInput.width, orientInput.height)
        } catch (_: Exception) {
        }
      }
      row["orient"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      val upright = if (warped != null && useQuad != null) {
        try {
          AutoCorrect.rotateWarped(warped.pixels, warped.width, warped.height, 0)
        } catch (_: Exception) {
          null
        }
      } else {
        null
      }
      row["rotate"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      if (upright != null && useQuad != null) {
        try {
          AutoCorrect.estimateSkew(upright.pixels, upright.width, upright.height)
        } catch (_: Exception) {
        }
      }
      row["skew"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      var trim = AutoCorrect.CropFractions.ZERO
      if (warped != null && useQuad != null) {
        try {
          trim = AutoCorrect.estimateTrim(warped.pixels, warped.width, warped.height)
          trim = AutoCorrect.vetoTextBands(warped.pixels, warped.width, warped.height, trim)
        } catch (_: Exception) {
        }
      }
      row["trim"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      if (warped != null && useQuad != null) {
        try {
          SkinTrim.estimate(
            warped.pixels, warped.width, warped.height,
            trim.left, trim.top, trim.right, trim.bottom
          )
        } catch (_: Exception) {
        }
      }
      row["skin"] = ms(System.nanoTime() - t)
      t = System.nanoTime()
      try {
        AutoCorrect.correct(det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h)
      } catch (_: Exception) {
      }
      row["total"] = ms(System.nanoTime() - t)
      if (useQuad != null) quads++
      for ((k, v) in row) acc[k]!!.add(v)
      println(
        "PERF-ROW set=$set file=${file.name} quad=${useQuad != null} " +
          stages.joinToString(" ") { k -> "$k=${"%.1f".format(java.util.Locale.US, row[k])}" }
      )
    }
    println("PERF-SUMMARY n=${acc["total"]!!.size} quads=$quads")
    for (k in stages) {
      val s = acc[k]!!.sorted()
      val mean = if (s.isEmpty()) Double.NaN else s.average()
      println(
        "PERF-STAGE $k mean=${"%.1f".format(java.util.Locale.US, mean)} " +
          "p50=${"%.1f".format(java.util.Locale.US, percentile(s, 0.5))} " +
          "p90=${"%.1f".format(java.util.Locale.US, percentile(s, 0.9))} " +
          "max=${"%.1f".format(java.util.Locale.US, s.maxOrNull() ?: Double.NaN)}"
      )
    }
    println("PERF-END")
  }
}
