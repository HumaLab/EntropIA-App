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
 * T22 tilt probe (opt-in): runs the real AutoCorrect on classic-only and on
 * the production both-models path and writes one JSON line per photo with
 * the quad (original px), rotation and straighten of each path, plus the GT
 * corners and the user rotation from the sidecar.
 *
 * Scored with scripts/deskew/tilt_metric.py --probe-lines (residual tilt of
 * the GT quad in the app output frame). Skipped unless TILT_OUT is set.
 *
 * Corner weights mirror UserGtShipRuleTest (held-out where models are
 * involved): per-fold detectors for agn1912/capturas, the shipped v3 for
 * agn1915/agn1917/agn1918. The orientation model is the catalogued
 * pp-lcnet-doc-ori under ENTROPIA_ML_MODELS.
 */
class TiltProbeTest {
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

  private data class Dec(val px: IntArray, val w: Int, val h: Int, val stride: Int)
  private fun dec(file: File, edge: Int): Dec {
    val (a, ow, oh) = readPng(file)!!
    var s = 1; val lg = maxOf(ow, oh)
    while (lg / (s * 2) >= edge) s *= 2
    val w = (ow + s - 1) / s; val h = (oh + s - 1) / s
    val o = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) o[y * w + x] = a[minOf(y * s, oh - 1) * ow + minOf(x * s, ow - 1)]
    return Dec(o, w, h, s)
  }

  private fun sha(f: File): String =
    MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

  private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)

  private fun quadJson(q: List<EditMath.NPoint>?, det: Dec): String {
    if (q == null) return "null"
    return "[" + q.joinToString(",") { p ->
      "[${fmt(p.x * (det.w - 1) * det.stride)},${fmt(p.y * (det.h - 1) * det.stride)}]"
    } + "]"
  }

  @Test
  fun probe() {
    val outPath = System.getenv("TILT_OUT") ?: ""
    Assume.assumeTrue("TILT_OUT unset", outPath.isNotBlank())
    val dir = (System.getenv("ENTROPIA_EVAL_DIR") ?: "").trim()
    Assume.assumeTrue("ENTROPIA_EVAL_DIR unset", dir.isNotBlank())
    val set = (System.getenv("TILT_SET") ?: "").trim()
    Assume.assumeTrue("TILT_SET unset", set.isNotBlank())
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("ENTROPIA_ML_MODELS unset", modelsDir.isNotBlank())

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

    val imgDir = File(dir, "images")
    val pngs = imgDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }!!.sortedBy { it.name }
    val sb = StringBuilder()
    var n = 0
    for (png in pngs) {
      val id = png.nameWithoutExtension
      val sc = File(imgDir, "$id.json").readText()
      val nums = Regex("-?\\d+(?:\\.\\d+)?").findAll(sc.substringAfter("\"corners\"").substringBefore("]").let {
        // corners array may nest; take the raw block between "corners" and the matching close
        sc.substring(sc.indexOf("\"corners\""))
      }).map { it.value.toDouble() }.toList()
      if (nums.size < 8) continue
      val gt = (0 until 8 step 2).map { k -> "[${fmt(nums[k])},${fmt(nums[k + 1])}]" }.joinToString(",", "[", "]")
      val oi = sc.indexOf("\"orientation\"")
      val userRot = if (oi < 0) 0 else Regex("\\d+").find(sc.substring(oi, minOf(oi + 24, sc.length)))?.value?.toInt() ?: 0
      val det = dec(png, AutoCorrect.MEASURE_LONG_EDGE)
      val ref = dec(png, AutoCorrect.REFINE_LONG_EDGE)
      val classic = try {
        AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h)
      } catch (_: Exception) {
        AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
      }
      val gid = "$set:$id"
      val corner: AutoCorrect.CornerModel = if (set == "agn1917_eval" || set == "agn1915_eval" || set == "agn1918_eval") {
        v3det
      } else {
        foldDet[foldOf[gid] ?: continue]
      }
      // Live DQ guess (same detector the agreement policy reads) for
      // mask-coverage analysis: the quad + confidence it voted.
      val liveDq = try {
        corner.predict(det.px, det.w, det.h)
      } catch (_: Exception) {
        null
      }
      val liveDqJson = if (liveDq != null) {
        val pts = liveDq.quad.map { q ->
          "[${fmt(q.x * (det.w - 1) * det.stride)},${fmt(q.y * (det.h - 1) * det.stride)}]"
        }
        ",\"dq_quad\": [${pts.joinToString(",")}], \"dq_conf\": ${liveDq.confidence}"
      } else {
        ",\"dq_quad\": null, \"dq_conf\": null"
      }
      val both = try {
        AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, oriModel, corner)
      } catch (_: Exception) {
        AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
      }
      sb.append("{\"id\":\"$id\",\"set\":\"$set\",\"dw\":${det.w},\"dh\":${det.h},\"stride\":${det.stride},")
        .append("\"gt\":$gt,\"user_rot\":$userRot,")
        .append("\"classic_quad\":${quadJson(classic.quad, det)},\"classic_rot\":${classic.rotationDegrees},")
        .append("\"classic_str\":${classic.straightenDegrees},\"classic_method\":\"${classic.straightenMethod}\",\"classic_reason\":\"${classic.orientationReason}\",")
        .append("\"both_quad\":${quadJson(both.quad, det)},\"both_rot\":${both.rotationDegrees},")
        .append("\"both_str\":${both.straightenDegrees},\"both_method\":\"${both.straightenMethod}\",\"both_src\":\"${both.cornerSource}\",")
        .append("\"both_scope\":${both.orientationScope?.let { "\"$it\"" } ?: "null"},")
        .append("\"both_osrc\":\"${both.orientationSource}\"$liveDqJson}\n")
      n++
      if (n % 10 == 0) println("TiltProbe: $n $gid")
    }
    File(outPath).writeText(sb.toString())
    println("TiltProbe: wrote $n photos to $outPath")
  }
}
