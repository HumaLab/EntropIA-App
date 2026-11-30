package app.tauri.capture

import app.tauri.capture.ml.DocOrientationClassifier
import app.tauri.capture.ml.DocQuadDetector
import app.tauri.capture.ml.ModelCatalog
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Inflater

/**
 * T23 latency probe (opt-in): per-photo AutoCorrect.correct wall time on
 * the JVM at the device input sizes (det <= 800, ref <= 1600 long edge),
 * with the v3 weights and the both-models path, plus the classic-only
 * path for reference. One JSON line per photo to $LAT23_OUT with both
 * timings, quad presence, corner source and straighten method.
 * Skipped unless LAT23_OUT is set. Scored with scripts/t23/latency_stats.py.
 */
class LatencyT23Test {
  private fun readPng(file: File): Triple<IntArray, Int, Int>? {
    val data = file.readBytes()
    var pos = 8; var w = 0; var h = 0; var ct = -1
    val idat = java.io.ByteArrayOutputStream()
    fun u32(a: Int) = ((data[a].toInt() and 255) shl 24) or ((data[a + 1].toInt() and 255) shl 16) or ((data[a + 2].toInt() and 255) shl 8) or (data[a + 3].toInt() and 255)
    while (pos + 8 <= data.size) {
      val len = u32(pos); val type = String(data, pos + 4, 4, Charsets.US_ASCII); val st = pos + 8
      if (type == "IHDR") { w = u32(st); h = u32(st + 4); ct = data[st + 9].toInt() and 255 }
      else if (type == "IDAT") idat.write(data, st, len) else if (type == "IEND") break
      pos = st + len + 4
    }
    if (w <= 0 || h <= 0) return null
    val ch = if (ct == 2) 3 else 4
    val inf = Inflater(); inf.setInput(idat.toByteArray())
    val stride = w * ch; val out = ByteArray(h * (stride + 1)); var got = 0
    while (!inf.finished() && got < out.size) { val n = inf.inflate(out, got, out.size - got); if (n <= 0) break; got += n }
    inf.end(); if (got != out.size) return null
    val px = IntArray(w * h); val prev = ByteArray(stride); var p = 0
    for (y in 0 until h) {
      val f = out[p++].toInt() and 255
      val cur = ByteArray(stride) { out[p++] }
      for (i in cur.indices) {
        val a = cur[i].toInt() and 255; val b = prev[i].toInt() and 255
        val l = if (i >= ch) cur[i - ch].toInt() and 255 else 0
        val ul = if (i >= ch) prev[i - ch].toInt() and 255 else 0
        val r = when (f) { 0 -> a; 1 -> a + l; 2 -> a + b; 3 -> a + ((l + b) shr 1)
          else -> { val pp = l + b - ul; val pa = Math.abs(pp - l); val pb = Math.abs(pp - b); val pc = Math.abs(pp - ul)
            a + (if (pa <= pb && pa <= pc) l else if (pb <= pc) b else ul) } }
        cur[i] = r.toByte()
      }
      for (x in 0 until w) px[y * w + x] = (255 shl 24) or ((cur[x * ch].toInt() and 255) shl 16) or ((cur[x * ch + 1].toInt() and 255) shl 8) or (cur[x * ch + 2].toInt() and 255)
      for (i in cur.indices) prev[i] = cur[i]
    }
    return Triple(px, w, h)
  }

  private data class Dec(val px: IntArray, val w: Int, val h: Int)
  private fun dec(file: File, edge: Int): Dec {
    val (a, ow, oh) = readPng(file)!!
    var s = 1; val lg = maxOf(ow, oh)
    while (lg / (s * 2) >= edge) s *= 2
    val w = (ow + s - 1) / s; val h = (oh + s - 1) / s
    val o = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) o[y * w + x] = a[minOf(y * s, oh - 1) * ow + minOf(x * s, ow - 1)]
    return Dec(o, w, h)
  }

  private fun sha(f: File): String =
    MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

  @Test
  fun probe() {
    val outPath = System.getenv("LAT23_OUT") ?: ""
    Assume.assumeTrue("LAT23_OUT unset", outPath.isNotBlank())
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("ENTROPIA_ML_MODELS unset", modelsDir.isNotBlank())
    val sets = (System.getenv("LAT23_SETS") ?: "agn1912_eval,capturas_eval,agn1915_eval,agn1917_eval,agn1918_eval").split(",").map { it.trim() }.filter { it.isNotBlank() }

    val oriSpec = ModelCatalog.byId("pp-lcnet-doc-ori")!!
    val oriFile = File(File(modelsDir), "pp-lcnet-doc-ori/inference.onnx")
    Assume.assumeTrue("missing ori weights", oriFile.isFile)
    val oriModel = DocOrientationClassifier(oriFile, oriSpec.id, oriSpec.version, oriSpec.files.first().sha256)

    val foldOf = HashMap<String, Int>()
    for (i in 0..4) {
      val t = File("/tmp/entropia-ml/docquad-train/data_user/fold$i.json").readText()
      Regex("\"(agn|cap):([^\"]+)\"").findAll(t).forEach {
        val s = if (it.groupValues[1] == "agn") "agn1912_eval" else "capturas_eval"
        foldOf["$s:${it.groupValues[2]}"] = i
      }
    }
    val runs = File("/tmp/entropia-ml/docquad-train/runs")
    val v3file = File("/tmp/entropia-ml/models_v3/docquadnet-256/docquadnet256-entropia-v3.onnx")
    val v3sha = sha(v3file)
    check(v3sha == "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7") { "v3 sha $v3sha" }
    val v3det = DocQuadDetector(v3file, "docquadnet-256", "3af429a", v3sha)
    val foldDet = (0..4).map { i ->
      val f = File(runs, "v3fold$i/docquad.onnx"); DocQuadDetector(f, "docquadnet-256-fold$i", "3af429a", sha(f))
    }

    val sb = StringBuilder()
    var n = 0
    // JIT/ORT warmup on the first photo (untimed).
    var warmed = false
    for (set in sets) {
      val imgDir = File("/tmp/entropia-ml/user_gt/$set/images")
      val pngs = imgDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }!!.sortedBy { it.name }
      for (png in pngs) {
        val id = png.nameWithoutExtension
        val gid = "$set:$id"
        val det = dec(png, AutoCorrect.MEASURE_LONG_EDGE)
        val ref = dec(png, AutoCorrect.REFINE_LONG_EDGE)
        val corner: AutoCorrect.CornerModel = if (set == "agn1917_eval" || set == "agn1915_eval" || set == "agn1918_eval") {
          v3det
        } else {
          foldDet[foldOf[gid] ?: continue]
        }
        val policy = AutoCorrect.CropPolicy.fromLevel(3, "3af429a")
        if (!warmed) {
          try { AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h) } catch (_: Exception) { }
          try { AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, oriModel, corner, policy) } catch (_: Exception) { }
          warmed = true
        }
        val t0 = System.nanoTime()
        val classic = try {
          AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h)
        } catch (_: Exception) {
          AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
        }
        val classicMs = (System.nanoTime() - t0) / 1e6
        val t1 = System.nanoTime()
        val both = try {
          AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, oriModel, corner, policy)
        } catch (_: Exception) {
          AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
        }
        val bothMs = (System.nanoTime() - t1) / 1e6
        n++
        sb.append("{\"id\":\"$id\",\"set\":\"$set\",")
          .append("\"classic_ms\":${String.format(Locale.US, "%.2f", classicMs)},")
          .append("\"both_ms\":${String.format(Locale.US, "%.2f", bothMs)},")
          .append("\"classic_quad\":${classic.quad != null},\"both_quad\":${both.quad != null},")
          .append("\"both_src\":\"${both.cornerSource}\",")
          .append("\"both_method\":\"${both.straightenMethod}\",")
          .append("\"both_rot\":${both.rotationDegrees},\"classic_rot\":${classic.rotationDegrees}}\n")
        if (n % 20 == 0) println("Lat23: $n timed")
      }
    }
    File(outPath).writeText(sb.toString())
    println("Lat23: wrote $n photos to $outPath")
  }
}
