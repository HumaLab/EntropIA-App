package app.tauri.capture

import app.tauri.capture.ml.DocQuadDetector
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Inflater

/**
 * T19 ship-rule probe (opt-in): runs the real AutoCorrect with the shipped
 * per-model presets and live JVM DocQuad votes over the user-annotated eval
 * sets, writing one JSON line per photo to $T19_OUT. Skipped unless T19_OUT
 * is set. Score with scripts/docquad-train/user_gt_ship_rule_jvm.py, which
 * fails when v3 harm exceeds legacy at any level or type or any loss > 3%.
 */
class UserGtShipRuleTest {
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

  private class Cached(val d: AutoCorrect.CornerModel) : AutoCorrect.CornerModel {
    var done = false; var g: AutoCorrect.CornerGuess? = null; var calls = 0
    override fun predict(argb: IntArray, w: Int, h: Int): AutoCorrect.CornerGuess? {
      calls++
      if (!done) { g = d.predict(argb, w, h); done = true }
      return g
    }
  }

  @Test
  fun probe() {
    val outPath = System.getenv("T19_OUT") ?: ""
    Assume.assumeTrue("T19_OUT unset", outPath.isNotBlank())
    val limit = (System.getenv("T19_LIMIT") ?: "0").toInt()
    val root = File("/tmp/entropia-ml/user_gt")
    val runs = File("/tmp/entropia-ml/docquad-train/runs")
    val v3file = File("/tmp/entropia-ml/models_v3/docquadnet-256/docquadnet256-entropia-v3.onnx")
    val legacyFile = File("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")
    val v3sha = sha(v3file)
    check(v3sha == "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7") { "v3 sha $v3sha" }
    // folds
    val foldOf = HashMap<String, Int>()
    for (i in 0..4) {
      val t = File("/tmp/entropia-ml/docquad-train/data_user/fold$i.json").readText()
      Regex("\"(agn|cap):([^\"]+)\"").findAll(t).forEach {
        val set = if (it.groupValues[1] == "agn") "agn1912_eval" else "capturas_eval"
        foldOf["$set:${it.groupValues[2]}"] = i
      }
    }
    check(foldOf.size == 112) { "folds ${foldOf.size}" }
    val foldDet = (0..4).map { i ->
      val f = File(runs, "v3fold$i/docquad.onnx"); DocQuadDetector(f, "docquadnet-256-fold$i", "3af429a", sha(f))
    }
    val v3det = DocQuadDetector(v3file, "docquadnet-256", "3af429a", v3sha)
    val legDet = DocQuadDetector(legacyFile, "docquadnet-256-legacy", "a72a7cf", sha(legacyFile))

    val sb = StringBuilder()
    var n = 0
    for (set in (System.getenv("T19_SETS") ?: "agn1912_eval,capturas_eval,agn1917_eval").split(",")) {
      val imgs = File(root, "$set/images").listFiles { f -> f.name.endsWith(".png") }!!.sortedBy { it.name }
      for (png in imgs) {
        val id = png.nameWithoutExtension
        val sc = File(png.parentFile, "$id.json").readText()
        val flags = sc.substringAfter("\"flags\"").substringBefore("]")
        if (flags.contains("no_corner_gt") || flags.contains("orientation-only") || flags.contains("non-document")) continue
        val type = Regex("type:(\\w+)").find(flags)?.groupValues?.get(1) ?: continue
        if (limit > 0 && n >= limit) continue
        n++
        val gid = "$set:$id"
        val fold = foldOf[gid]
        val v3m: DocQuadDetector = if (set == "agn1917_eval" || set == "agn1915_eval" || set == "agn1918_eval") v3det else foldDet[fold ?: error("no fold for $gid")]
        val det = dec(png, AutoCorrect.MEASURE_LONG_EDGE)
        val ref = dec(png, AutoCorrect.REFINE_LONG_EDGE)
        val configs = listOf(
          Triple("v3_ship", Cached(v3m), "3af429a"),      // shipped: v3 table selected by version
          Triple("legacy", Cached(legDet), "a72a7cf"),    // 0.1.7: legacy model + legacy table
          Triple("v3_oldtable", Cached(v3m), null as String?) // 0.1.8 device behaviour
        )
        for ((cfg, model, ver) in configs) {
          for (level in 1..5) {
            val policy = AutoCorrect.CropPolicy.fromLevel(level, ver)
            val r = AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, null, model, policy)
            val q = r.quad
            val qs = if (q == null) "null" else q.joinToString(",", "[", "]") { p ->
              "[${fmt(p.x * (det.w - 1) * det.stride)},${fmt(p.y * (det.h - 1) * det.stride)}]"
            }
            sb.append("{\"cfg\":\"$cfg\",\"gid\":\"$gid\",\"set\":\"$set\",\"type\":\"$type\",\"level\":$level,")
              .append("\"fold\":${fold ?: -1},\"src\":\"${r.cornerSource}\",\"outset\":${r.cornerOutsetPct},")
              .append("\"mconf\":${r.cornerModelConfidence},\"iou\":${r.cornerAgreementIoU ?: "null"},\"quad\":$qs}\n")
          }
        }
        println("T19Probe: $n $gid")
      }
    }
    File(outPath).writeText(sb.toString())
    println("T19Probe: wrote $n photos to $outPath")
  }

  /** T24 S5-S8: v4 ship-rule probe. Same production path as [probe] (real
   * AutoCorrect with the shipped per-model presets), but over the 219
   * user photos (data_v4 folds) + AGN 1919 final: v3_ship baseline vs the
   * v4 candidate (held-out per-fold weights, v4final on AGN 1919 which no
   * fold ever trained on) with the SHIPPED v4 table (an experimental
   * candidate may still travel in T24_V4_TABLE). T27 adds the "v4_ship"
   * cfg (pinned shipped-T24 rows) beside "v4" (the T27 user table that
   * backs production); the default selects the user table via
   * [AutoCorrect.CropPolicy.presetsFor]. Env: T24_V4_OUT (required),
   * T24_V4_SETS, T24_V4_LIMIT, T24_V4_RUNS, T24_FOLDS_DIR, T24_V4_TABLE. */
  @Test
  fun probeV4() {
    val outPath = System.getenv("T24_V4_OUT") ?: ""
    Assume.assumeTrue("T24_V4_OUT unset", outPath.isNotBlank())
    val limit = (System.getenv("T24_V4_LIMIT") ?: "0").toInt()
    val root = File("/tmp/entropia-ml/user_gt")
    val runs = File(System.getenv("T24_V4_RUNS")
      ?: "/tmp/entropia-ml/docquad-train/runs")
    val foldsDir = File(System.getenv("T24_FOLDS_DIR")
      ?: "/tmp/entropia-ml/docquad-train/data_v4")
    val v3file = File("/tmp/entropia-ml/models_v3/docquadnet-256/docquadnet256-entropia-v3.onnx")
    val legacyFile = File("/tmp/entropia-ml/models/docquadnet-256/docquadnet256_trained_opset17.ort")
    val v3sha = sha(v3file)
    check(v3sha == "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7") { "v3 sha $v3sha" }
    val foldOf = HashMap<String, Int>()
    for (i in 0..4) {
      val t = File(foldsDir, "fold$i.json").readText()
      Regex("\"((?:agn1915:|agn:|cap:|1917:|1918:))([^\"]+)\"").findAll(t).forEach {
        val set = when (it.groupValues[1]) {
          "agn:" -> "agn1912_eval"
          "cap:" -> "capturas_eval"
          "agn1915:" -> "agn1915_eval"
          "1917:" -> "agn1917_eval"
          else -> "agn1918_eval"
        }
        foldOf["$set:${it.groupValues[2]}"] = i
      }
    }
    check(foldOf.size == 219) { "folds ${foldOf.size}" }
    val v4det = (0..4).map { i ->
      val f = File(runs, "v4fold$i/docquad.onnx")
      DocQuadDetector(f, "docquadnet-256-v4fold$i", "t24v4", sha(f))
    }
    val v4finFile = File(runs, "v4final/docquad.onnx")
    val v4fin = DocQuadDetector(v4finFile, "docquadnet-256-v4final", "t24v4", sha(v4finFile))
    val v3det = DocQuadDetector(v3file, "docquadnet-256", "3af429a", v3sha)
    val legDet = DocQuadDetector(legacyFile, "docquadnet-256-legacy", "a72a7cf", sha(legacyFile))
    val v4table = v4TableFromEnv()
    val sb = StringBuilder()
    var n = 0
    for (set in (System.getenv("T24_V4_SETS")
      ?: "agn1912_eval,capturas_eval,agn1915_eval,agn1917_eval,agn1918_eval,agn1919_eval").split(",")) {
      val imgs = File(root, "$set/images").listFiles { f -> f.name.endsWith(".png") }!!.sortedBy { it.name }
      for (png in imgs) {
        val id = png.nameWithoutExtension
        val sc = File(png.parentFile, "$id.json").readText()
        val flags = sc.substringAfter("\"flags\"").substringBefore("]")
        if (flags.contains("no_corner_gt") || flags.contains("orientation-only") || flags.contains("non-document")) continue
        val type = Regex("type:(\\w+)").find(flags)?.groupValues?.get(1) ?: continue
        if (limit > 0 && n >= limit) continue
        n++
        val gid = "$set:$id"
        val fold = foldOf[gid]
        val v4m: DocQuadDetector = if (set == "agn1919_eval") v4fin else v4det[fold ?: error("no fold for $gid")]
        val det = dec(png, AutoCorrect.MEASURE_LONG_EDGE)
        val ref = dec(png, AutoCorrect.REFINE_LONG_EDGE)
        val cfgs = listOf(
          Pair("v3_ship", Cached(v3det)),
          Pair("legacy", Cached(legDet)),
          Pair("v4", Cached(v4m)),
          // T27: the shipped T24 calibration for the level-by-level
          // user-table comparison (pinned rows, never the default).
          Pair("v4_ship", Cached(v4m))
        )
        for ((cfg, model) in cfgs) {
          for (level in 1..5) {
            val policy = when (cfg) {
              "v3_ship" -> AutoCorrect.CropPolicy.fromLevel(level, "3af429a")
              "legacy" -> AutoCorrect.CropPolicy.fromLevel(level, "a72a7cf")
              "v4_ship" -> AutoCorrect.CropPolicy.PRESETS_V4[level - 1]
              else -> v4table[level - 1]
            }
            val r = AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, null, model, policy)
            val q = r.quad
            val qs = if (q == null) "null" else q.joinToString(",", "[", "]") { p ->
              "[${fmt(p.x * (det.w - 1) * det.stride)},${fmt(p.y * (det.h - 1) * det.stride)}]"
            }
            sb.append("{\"cfg\":\"$cfg\",\"gid\":\"$gid\",\"set\":\"$set\",\"type\":\"$type\",\"level\":$level,")
              .append("\"fold\":${fold ?: -1},\"src\":\"${r.cornerSource}\",\"outset\":${r.cornerOutsetPct},")
              .append("\"mconf\":${r.cornerModelConfidence},\"iou\":${r.cornerAgreementIoU ?: "null"},\"quad\":$qs}\n")
          }
        }
        println("T24Probe: $n $gid")
      }
    }
    File(outPath).writeText(sb.toString())
    println("T24Probe: wrote $n photos to $outPath")
  }

  /** T27 default candidate table: the T27 user table backing production
   * ([AutoCorrect.CropPolicy.presetsFor] for the v4 revision). A
   * recalibrated proposal may still travel in T24_V4_TABLE (35 comma
   * doubles, "null" for absent optionals, row-major 5 levels x 7
   * params) for experiments; an empty env runs the SHIPPED user-table
   * integration. The shipped T24 calibration travels as the explicit
   * "v4_ship" cfg (pinned [AutoCorrect.CropPolicy.PRESETS_V4] rows).
   */
  private fun v4TableFromEnv(): List<AutoCorrect.CropPolicy> {
    val raw = (System.getenv("T24_V4_TABLE") ?: "").trim()
    if (raw.isEmpty()) return AutoCorrect.CropPolicy.presetsFor(AutoCorrect.CORNER_MODEL_V4_VERSION)
    val t = raw.split(",").map { it.trim() }
    require(t.size == 35) { "T24_V4_TABLE needs 35 values" }
    fun opt(s: String): Double? = if (s == "null") null else s.toDouble()
    return (0 until 5).map { lv ->
      val o = lv * 7
      AutoCorrect.CropPolicy(t[o].toDouble(), t[o + 1].toDouble(), opt(t[o + 2]), opt(t[o + 3]),
        t[o + 4].toDouble(), t[o + 5].toDouble(), opt(t[o + 6]))
    }
  }

  /** Label key (anotar) -> user_gt gid for the T24 orientation labels. */
  private fun oriGidOf(key: String): String? {
    val id = key.substringAfter(":", key)
    if (id == key) return null
    val set = when {
      key.startsWith("agn:") -> "agn1912_eval"
      key.startsWith("cap:") -> "capturas_eval"
      key.startsWith("agn1915:") -> "agn1915_eval"
      key.startsWith("agn1917:") -> "agn1917_eval"
      key.startsWith("agn1918:") -> "agn1918_eval"
      key.startsWith("agn1919:") -> "agn1919_eval"
      else -> return null
    }
    return "$set:$id"
  }

  /** T24 S5-S6: production orientation policy probe (0.1.12: agreement +
   * DQ-crop scope + neural-alone >= 0.85) with the shipped orientation
   * weights vs the held-out fine-tuned ones, in the real [AutoCorrect]
   * path (corner setup from T24_ORI_CORNER: v3 production or the v4
   * candidate). Expected rotation = rot_warped from T24_ORI_LABELS
   * (rotation to apply to the warped page). Levels from T24_ORI_LEVELS
   * (default "3,5"). Env: T24_ORI_OUT (required), T24_ORI_SETS,
   * T24_ORI_LIMIT, T24_ORI_CURRENT, T24_ORI_RUNS, T24_ORI_CORNER,
   * T24_FOLDS_DIR, T24_V4_RUNS, T24_V4_TABLE. */
  @Test
  fun orientationProbe() {
    val outPath = System.getenv("T24_ORI_OUT") ?: ""
    Assume.assumeTrue("T24_ORI_OUT unset", outPath.isNotBlank())
    val limit = (System.getenv("T24_ORI_LIMIT") ?: "0").toInt()
    val levels = (System.getenv("T24_ORI_LEVELS") ?: "3,5").split(",")
      .map { it.trim().toInt() }.filter { it in 1..5 }
    require(levels.isNotEmpty()) { "T24_ORI_LEVELS empty" }
    val root = File("/tmp/entropia-ml/user_gt")
    val labelsText = File(System.getenv("T24_ORI_LABELS")
      ?: "/tmp/entropia-ml/orient-train/labels_warped.json").readText()
    val expected = HashMap<String, Int>()
    Regex("\"([^\"]+)\":\\s*\\{[^}]*?\"rot_warped\":\\s*(\\d+)")
      .findAll(labelsText).forEach {
        val gid = oriGidOf(it.groupValues[1]) ?: return@forEach
        expected[gid] = it.groupValues[2].toInt()
      }
    check(expected.size == 249) { "labels ${expected.size}" }
    val foldsDir = File(System.getenv("T24_FOLDS_DIR")
      ?: "/tmp/entropia-ml/docquad-train/data_v4")
    val foldOf = HashMap<String, Int>()
    for (i in 0..4) {
      val t = File(foldsDir, "fold$i.json").readText()
      Regex("\"((?:agn1915:|agn:|cap:|1917:|1918:))([^\"]+)\"").findAll(t).forEach {
        val set = when (it.groupValues[1]) {
          "agn:" -> "agn1912_eval"
          "cap:" -> "capturas_eval"
          "agn1915:" -> "agn1915_eval"
          "1917:" -> "agn1917_eval"
          else -> "agn1918_eval"
        }
        foldOf["$set:${it.groupValues[2]}"] = i
      }
    }
    val cornerMode = (System.getenv("T24_ORI_CORNER") ?: "v3").trim()
    val runs = File(System.getenv("T24_V4_RUNS")
      ?: "/tmp/entropia-ml/docquad-train/runs")
    val v3file = File("/tmp/entropia-ml/models_v3/docquadnet-256/docquadnet256-entropia-v3.onnx")
    val v3sha = sha(v3file)
    check(v3sha == "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7") { "v3 sha $v3sha" }
    val v3det = DocQuadDetector(v3file, "docquadnet-256", "3af429a", v3sha)
    val v4det = (0..4).map { i ->
      val f = File(runs, "v4fold$i/docquad.onnx")
      DocQuadDetector(f, "docquadnet-256-v4fold$i", "t24v4", sha(f))
    }
    val v4finFile = File(runs, "v4final/docquad.onnx")
    val v4fin = DocQuadDetector(v4finFile, "docquadnet-256-v4final", "t24v4", sha(v4finFile))
    val v4table = v4TableFromEnv()
    val curFile = File(System.getenv("T24_ORI_CURRENT")
      ?: "/tmp/entropia-ml/models/pp-lcnet-doc-ori/inference.onnx")
    val curSha = sha(curFile)
    val curOri = app.tauri.capture.ml.DocOrientationClassifier(
      curFile, "pp-lcnet-doc-ori", "7330ab7", curSha)
    val oriRuns = File(System.getenv("T24_ORI_RUNS") ?: "/tmp/entropia-ml/orient-train")
    val candOri = (0..4).map { i ->
      val f = File(oriRuns, "ori_fold$i/model.onnx")
      app.tauri.capture.ml.DocOrientationClassifier(f, "pp-lcnet-doc-ori-fold$i", "t24ori", sha(f))
    }
    val finOriFile = File(oriRuns, "ori_final/model.onnx")
    val finOri = app.tauri.capture.ml.DocOrientationClassifier(
      finOriFile, "pp-lcnet-doc-ori-final", "t24ori", sha(finOriFile))
    val sb = StringBuilder()
    var n = 0
    for (set in (System.getenv("T24_ORI_SETS")
      ?: "agn1912_eval,capturas_eval,agn1915_eval,agn1917_eval,agn1918_eval,agn1919_eval").split(",")) {
      val imgs = File(root, "$set/images").listFiles { f -> f.name.endsWith(".png") }!!.sortedBy { it.name }
      for (png in imgs) {
        val id = png.nameWithoutExtension
        val gid = "$set:$id"
        val exp = expected[gid] ?: continue
        val sc = File(png.parentFile, "$id.json").readText()
        val flags = sc.substringAfter("\"flags\"").substringBefore("]")
        if (flags.contains("no_corner_gt") || flags.contains("orientation-only") || flags.contains("non-document")) continue
        val type = Regex("type:(\\w+)").find(flags)?.groupValues?.get(1) ?: continue
        if (limit > 0 && n >= limit) continue
        n++
        val fold = foldOf[gid]
        val det = dec(png, AutoCorrect.MEASURE_LONG_EDGE)
        val ref = dec(png, AutoCorrect.REFINE_LONG_EDGE)
        val cornerM: AutoCorrect.CornerModel = if (cornerMode == "v4") {
          if (set == "agn1919_eval") v4fin else v4det[fold ?: error("no fold for $gid")]
        } else {
          v3det
        }
        val candM: app.tauri.capture.ml.DocOrientationClassifier =
          if (set == "agn1919_eval") finOri else candOri[fold ?: error("no fold for $gid")]
        for (level in levels) {
          val policy = if (cornerMode == "v4") v4table[level - 1]
            else AutoCorrect.CropPolicy.fromLevel(level, "3af429a")
          for ((cfg, om) in listOf(Pair("current", curOri), Pair("candidate", candM))) {
            val cm = Cached(cornerM)
            val r = AutoCorrect.correct(det.px, det.w, det.h, null, ref.px, ref.w, ref.h, om, cm, policy)
            sb.append("{\"cfg\":\"$cfg\",\"gid\":\"$gid\",\"set\":\"$set\",\"type\":\"$type\",\"level\":$level,")
              .append("\"fold\":${fold ?: -1},\"expected\":$exp,\"rotation\":${r.rotationDegrees},")
              .append("\"scope\":\"${r.orientationScope ?: "-"}\",\"source\":\"${r.orientationSource}\",")
              .append("\"prob\":${r.orientationProbability},\"neural\":${r.orientationNeuralRotation ?: "null"},")
              .append("\"nprob\":${r.orientationNeuralProbability ?: "null"}}\n")
          }
        }
        println("T24Ori: $n $gid")
      }
    }
    File(outPath).writeText(sb.toString())
    println("T24Ori: wrote $n photos to $outPath")
  }
}
