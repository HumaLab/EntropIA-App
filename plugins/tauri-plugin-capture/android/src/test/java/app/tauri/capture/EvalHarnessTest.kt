package app.tauri.capture

import app.tauri.capture.ml.DocOrientationClassifier
import app.tauri.capture.ml.DocQuadDetector
import app.tauri.capture.ml.ModelCatalog
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.util.Locale
import java.util.zip.Inflater

/**
 * Minimal PNG reader (color type 2/6, bit depth 8, no interlace): the
 * JVM unit-test compile classpath is android.jar, so `javax.imageio`
 * is unavailable and `android.graphics` is stubbed. Pure `java.io` +
 * `java.util.zip` (real JDK classes under local unit tests) suffice.
 */

/**
 * Phase-0 eval harness (T3): runs the CLASSIC pipeline ([AutoCorrect.correct]
 * + [PageOrientation]) over an eval directory of JPGs with JSON sidecars and
 * writes per-image result JSONs. Gated by the `entropia.evalDir` system
 * property or the `ENTROPIA_EVAL_DIR` env var; skipped in normal runs so the
 * suite stays green and unaffected.
 *
 * Input layout: `<evalDir>/images/<id>.png` + `<id>.json` with
 * `{"id","corners":[[x,y]x4 TL,TR,BR,BL in image px],"orientation":deg,...}`.
 * Output: `<evalDir>/classic/<id>.json` with the quad in ORIGINAL image px.
 *
 * Decode mirrors `CapturePlugin.decodeDownscaled`: power-of-two subsample
 * (`inSampleSize` semantics: every s-th pixel, no smoothing) targeting the
 * 800 px detection decode and the 1600 px refine decode; focal length is
 * unknown on desktop, so null (same as a photo without EXIF focal tags).
 *
 * T8 S5: optional production-orientation check, env-gated so normal runs are
 * byte-identical. When `ENTROPIA_ML_MODELS` (or the `entropia.mlModels`
 * system property) points at a models dir containing
 * `pp-lcnet-doc-ori/inference.onnx`, the harness runs `AutoCorrect.correct`
 * a second time with a `DocOrientationClassifier` (agreement policy at
 * `ORIENTATION_NEURAL_THRESHOLD`, via `OnnxEngine` on the desktop ORT
 * already on the unit-test classpath) over the SAME warp input production
 * uses, and records the gated `prod_*` fields, including whether the
 * model was consulted and its vote. Unset: no extra fields, output identical.
 *
 * T5/T6 S5-S6: same env gate for the production corner model
 * (`docquadnet-256/` + the catalogued file, T18 v3 `.onnx`): a third run with
 * a `DocQuadDetector` as the `CornerModel` (P4 hull policy on the same
 * detection input production uses), recorded as the gated
 * `prod_corner_*` fields (`corner_policy.py --prod` scores them).
 */
class EvalHarnessTest {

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

  /** Minimal reader for our own GT sidecars (no org.json on JVM unit tests). */
  private fun readGt(file: File): Pair<List<Double>, Int>? {
    val t = try {
      file.readText()
    } catch (_: Exception) {
      return null
    }
    val ci = t.indexOf("\"corners\"")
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
    val oi = t.indexOf("\"orientation\"")
    val ori = if (oi < 0) 0 else Regex("\\d+").find(t.substring(oi, minOf(oi + 24, t.length)))?.value?.toInt() ?: 0
    return Pair(nums.take(8), ori)
  }

  private fun fmt(v: Double): String = String.format(Locale.US, "%.1f", v)

  /**
   * T5/T6 S5-S6: production corner model, env-gated like the
   * orientation one. Null unless `ENTROPIA_ML_MODELS`/`entropia.mlModels`
   * names a dir with the catalogued DocQuadNet weights; never throws
   * (a broken model must not break the classic harness — the error is
   * recorded per image instead).
   *
   * T19 S8: `ENTROPIA_EVAL_CORNER_MODEL`/`entropia.evalCornerModel`
   * (`<file>|<version>|<sha256>`) overrides the weights file the
   * detector loads (e.g. the superseded legacy `.ort` for the
   * legacy-vs-v3 comparison on one eval dir). The catalog version is
   * otherwise the single source of truth; the override is recorded in
   * `prod_corner_model` so votes stay attributable. Never throws.
   */
  private fun prodCornerModel(): Pair<AutoCorrect.CornerModel, String>? {
    val prop = System.getProperty("entropia.mlModels", "")
    val dir = (if (prop.isNotBlank()) prop else (System.getenv("ENTROPIA_ML_MODELS") ?: "")).trim()
    if (dir.isBlank()) return null
    val overrideProp = System.getProperty("entropia.evalCornerModel", "")
    val overrideRaw = (if (overrideProp.isNotBlank()) overrideProp
      else (System.getenv("ENTROPIA_EVAL_CORNER_MODEL") ?: "")).trim()
    if (overrideRaw.isNotBlank()) {
      val parts = overrideRaw.split("|")
      if (parts.size != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
        println("EvalHarnessTest: ENTROPIA_EVAL_CORNER_MODEL=$overrideRaw ignored: want <file>|<version>|<sha256>")
        return null
      }
      return try {
        val file = File(parts[0])
        if (!file.isFile) {
          println("EvalHarnessTest: ENTROPIA_EVAL_CORNER_MODEL=$overrideRaw ignored: weights missing")
          null
        } else {
          val model = DocQuadDetector(file, "docquadnet-256", parts[1], parts[2])
          Pair(model, "docquadnet-256@${parts[1]}")
        }
      } catch (e: Exception) {
        println("EvalHarnessTest: ENTROPIA_EVAL_CORNER_MODEL=$overrideRaw ignored: ${e.javaClass.simpleName}: ${e.message}")
        null
      }
    }
    return try {
      val spec = ModelCatalog.byId("docquadnet-256")
        ?: run {
          println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: model id docquadnet-256 missing from the catalog")
          return null
        }
      // T18 catalog-driven file name (v3 `.onnx`).
      val fileName = spec.files.firstOrNull()?.name ?: return null
      val file = File(File(dir), "docquadnet-256/$fileName")
      if (!file.isFile) {
        println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: weights missing at ${file.absolutePath}")
        return null
      }
      val sha = spec.files.firstOrNull()?.sha256
        ?: run {
          println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: catalog entry docquadnet-256 has no sha256")
          return null
        }
      val model = DocQuadDetector(file, spec.id, spec.version, sha)
      Pair(model, "${spec.id}@${spec.version}")
    } catch (e: Exception) {
      println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: ${e.javaClass.simpleName}: ${e.message}")
      null
    }
  }

  /**
   * T8 S5: production orientation model, env-gated (see class KDoc). Null
   * unless `ENTROPIA_ML_MODELS`/`entropia.mlModels` names a dir with the
   * catalogued PP-LCNet weights; never throws (a broken model must not
   * break the classic harness — the error is recorded per image instead).
   * R3-004: when the env IS set but unusable, one clear line names the
   * reason (a silent null used to look exactly like "env unset").
   */
  private fun prodOrientationModel(): Pair<AutoCorrect.OrientationModel, String>? {
    val prop = System.getProperty("entropia.mlModels", "")
    val dir = (if (prop.isNotBlank()) prop else (System.getenv("ENTROPIA_ML_MODELS") ?: "")).trim()
    if (dir.isBlank()) return null
    return try {
      val spec = ModelCatalog.byId("pp-lcnet-doc-ori")
        ?: run {
          println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: model id pp-lcnet-doc-ori missing from the catalog")
          return null
        }
      val file = File(File(dir), "pp-lcnet-doc-ori/inference.onnx")
      if (!file.isFile) {
        println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: weights missing at ${file.absolutePath}")
        return null
      }
      val sha = spec.files.firstOrNull()?.sha256
        ?: run {
          println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: catalog entry pp-lcnet-doc-ori has no sha256")
          return null
        }
      val model = DocOrientationClassifier(file, spec.id, spec.version, sha)
      Pair(model, "${spec.id}@${spec.version}")
    } catch (e: Exception) {
      println("EvalHarnessTest: ENTROPIA_ML_MODELS=$dir ignored: ${e.javaClass.simpleName}: ${e.message}")
      null
    }
  }

  @Test
  fun runEvalHarness() {
    val prop = System.getProperty("entropia.evalDir", "")
    val dir = (if (prop.isNotBlank()) prop else (System.getenv("ENTROPIA_EVAL_DIR") ?: "")).trim()
    Assume.assumeTrue("EvalHarnessTest needs entropia.evalDir or ENTROPIA_EVAL_DIR", dir.isNotBlank())
    val imgDir = File(dir, "images")
    Assume.assumeTrue("no images dir in $dir", imgDir.isDirectory)
    val jpgs = imgDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }?.sortedBy { it.name } ?: emptyList()
    Assume.assumeTrue("no eval images in $imgDir", jpgs.isNotEmpty())
    val outDir = File(dir, "classic")
    outDir.mkdirs()
    assertTrue("cannot write $outDir", outDir.isDirectory)

    var ran = 0
    // T8 S5: production orientation model when the env opts in (null otherwise).
    val prodModel = prodOrientationModel()
    if (prodModel != null) println("EvalHarnessTest: prod orientation model ${prodModel.second}")
    // T5/T6 S5-S6: production corner model (P4 hull policy) when the
    // env opts in (null otherwise). The corner run is separate from
    // the orientation one: the quad is decided before orientation and
    // orientation never moves it, so the corner fields isolate P4.
    val prodCorner = prodCornerModel()
    if (prodCorner != null) println("EvalHarnessTest: prod corner model ${prodCorner.second}")
    for (jpg in jpgs) {
      val id = jpg.nameWithoutExtension
      val gt = readGt(File(imgDir, "$id.json")) ?: continue
      val (gtCorners, gtOri) = gt
      val t0 = System.nanoTime()
      val det = decodeDownsampled(jpg, AutoCorrect.MEASURE_LONG_EDGE) ?: continue
      val ref = decodeDownsampled(jpg, AutoCorrect.REFINE_LONG_EDGE) ?: continue
      val tDecode = (System.nanoTime() - t0) / 1e6
      // Original (full-res) pixels for the oracle warp, downsampled like the refine decode.
      val t1 = System.nanoTime()
      val result = try {
        AutoCorrect.correct(det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h)
      } catch (_: Exception) {
        AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
      }
      val tCorrect = (System.nanoTime() - t1) / 1e6
      // T8 S5: production path — same inputs through the agreement policy
      // (inside AutoCorrect); classic fields above are untouched so
      // classic-only scoring is unaffected.
      var prodJson = ""
      if (prodModel != null) {
        try {
          val prod = AutoCorrect.correct(
            det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h, prodModel.first
          )
          val neuralProb = prod.orientationNeuralProbability?.toString() ?: "null"
          val neuralRot = prod.orientationNeuralRotation?.toString() ?: "null"
          val prodScope = prod.orientationScope?.let { "\"$it\"" } ?: "null"
          prodJson = ", \"prod_rotation\": ${prod.rotationDegrees}, " +
            "\"prod_orientation_probability\": ${prod.orientationProbability}, " +
            "\"prod_orientation_source\": \"${prod.orientationSource}\", " +
            "\"prod_orientation_scope\": $prodScope, " +
            "\"prod_orientation_model\": \"${prodModel.second}\", " +
            "\"prod_neural_consulted\": ${prod.orientationNeuralConsulted}, " +
            "\"prod_neural_rotation\": $neuralRot, " +
            "\"prod_neural_probability\": $neuralProb"
        } catch (_: Exception) {
          prodJson = ", \"prod_orientation_error\": \"inference-failed\""
        }
      }
      // T5/T6 S5-S6: production P4 corner path (corner model only;
      // orientation never moves the quad). The fitted hull quad travels
      // in original-image px like the classic quad above.
      var prodCornerJson = ""
      if (prodCorner != null) {
        try {
          // Live DQ guess on the same detection decode the agreement
          // policy reads (preset sweeps score thresholds against THIS
          // quad, not the desktop run_neural.py one, whose numerics
          // differ at the gates).
          val liveDqGuess = try {
            prodCorner.first.predict(det.pixels, det.w, det.h)
          } catch (_: Exception) {
            null
          }
          val liveDqJson = if (liveDqGuess != null) {
            val pts = liveDqGuess.quad.map { p ->
              val dx = p.x * (det.w - 1) * det.stride
              val dy = p.y * (det.h - 1) * det.stride
              "[${fmt(dx)}, ${fmt(dy)}]"
            }
            ", \"prod_dq_quad\": [${pts.joinToString(", ")}], " +
              "\"prod_dq_conf\": ${liveDqGuess.confidence}"
          } else {
            ", \"prod_dq_quad\": null, \"prod_dq_conf\": null"
          }
          val pc = AutoCorrect.correct(
            det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h, null, prodCorner.first
          )
          val pcQuadJson = if (pc.quad != null) {
            val pts = pc.quad.map { p ->
              val dx = p.x * (det.w - 1) * det.stride
              val dy = p.y * (det.h - 1) * det.stride
              "[${fmt(dx)}, ${fmt(dy)}]"
            }
            "[${pts.joinToString(", ")}]"
          } else {
            "null"
          }
          val pcIou = pc.cornerAgreementIoU?.toString() ?: "null"
          prodCornerJson = ", \"prod_corner_quad\": $pcQuadJson, " +
            "\"prod_corner_confidence\": ${pc.confidence}, " +
            "\"prod_corner_source\": \"${pc.cornerSource}\", " +
            "\"prod_corner_model\": \"${prodCorner.second}\", " +
            "\"prod_corner_consulted\": ${pc.cornerConsulted}, " +
            "\"prod_corner_model_confidence\": ${pc.cornerModelConfidence}, " +
            "\"prod_corner_agreement_iou\": $pcIou, " +
            "\"prod_corner_outset\": ${pc.cornerOutsetPct}" + liveDqJson
        } catch (_: Exception) {
          prodCornerJson = ", \"prod_corner_error\": \"inference-failed\""
        }
      }
      // T5c/T9 A: production combined path (BOTH models, as in Advanced
      // mode): the corner agreement runs first and orientation falls
      // back to the full frame when no quad applies. This is the
      // behavior the field test saw (and change A fixes).
      var prodBothJson = ""
      if (prodModel != null && prodCorner != null) {
        try {
          val pb = AutoCorrect.correct(
            det.pixels, det.w, det.h, null, ref.pixels, ref.w, ref.h, prodModel.first, prodCorner.first
          )
          val pbNeuralProb = pb.orientationNeuralProbability?.toString() ?: "null"
          val pbNeuralRot = pb.orientationNeuralRotation?.toString() ?: "null"
          val pbScope = pb.orientationScope?.let { "\"$it\"" } ?: "null"
          val pbIou = pb.cornerAgreementIoU?.toString() ?: "null"
          prodBothJson = ", \"prod_both_rotation\": ${pb.rotationDegrees}, " +
            "\"prod_both_orientation_source\": \"${pb.orientationSource}\", " +
            "\"prod_both_orientation_scope\": $pbScope, " +
            "\"prod_both_neural_consulted\": ${pb.orientationNeuralConsulted}, " +
            "\"prod_both_neural_rotation\": $pbNeuralRot, " +
            "\"prod_both_neural_probability\": $pbNeuralProb, " +
            "\"prod_both_corner_source\": \"${pb.cornerSource}\", " +
            "\"prod_both_corner_consulted\": ${pb.cornerConsulted}, " +
            "\"prod_both_corner_agreement_iou\": $pbIou"
        } catch (_: Exception) {
          prodBothJson = ", \"prod_both_error\": \"inference-failed\""
        }
      }
      // Oracle orientation: warp the GT quad at full detail, then estimate.
      val t2 = System.nanoTime()
      var oracleRot = 0
      var oracleConf = 0.0
      var oracleReason = "no-warp"
      try {
        val ow = ref.w
        val oh = ref.h
        val sx = (ow - 1).toDouble()
        val sy = (oh - 1).toDouble()
        // GT corners are in original-image px; the ref decode subsamples by ref.stride.
        val quad = (0 until 4).map { k ->
          EditMath.NPoint(gtCorners[k * 2] / ref.stride / sx, gtCorners[k * 2 + 1] / ref.stride / sy)
        }
        val warped = AutoCorrect.warpQuad(ref.pixels, ow, oh, quad, null, PageOrientation.ORIENTATION_LONG_EDGE)
        if (warped != null) {
          val o = PageOrientation.estimate(warped.pixels, warped.width, warped.height)
          oracleRot = o.rotationDegrees
          oracleConf = o.confidence
          oracleReason = o.reason
        }
      } catch (_: Exception) {
        oracleReason = "failed"
      }
      val tOracle = (System.nanoTime() - t2) / 1e6

      val quadJson = if (result.quad != null) {
        // Normalized over the detection decode (denominator w-1); map back
        // to original-image px through the subsample stride.
        val pts = result.quad.map { p ->
          val dx = p.x * (det.w - 1) * det.stride
          val dy = p.y * (det.h - 1) * det.stride
          "[${fmt(dx)}, ${fmt(dy)}]"
        }
        "[${pts.joinToString(", ")}]"
      } else {
        "null"
      }
      fun trimJson(t: AutoCorrect.CropFractions): String =
        "{\"left\": ${t.left}, \"top\": ${t.top}, \"right\": ${t.right}, \"bottom\": ${t.bottom}}"
      val json = "{" +
        "\"id\": \"$id\", " +
        "\"gt_orientation\": $gtOri, " +
        "\"quad\": $quadJson, " +
        "\"confidence\": ${result.confidence}, " +
        "\"rotation\": ${result.rotationDegrees}, " +
        "\"orientation_confidence\": ${result.orientationConfidence}, " +
        "\"orientation_reason\": \"${result.orientationReason}\", " +
        "\"oracle_rotation\": $oracleRot, " +
        "\"oracle_confidence\": $oracleConf, " +
        "\"oracle_reason\": \"$oracleReason\", " +
        "\"straighten\": ${result.straightenDegrees}, " +
        "\"trim\": ${trimJson(result.trim)}, " +
        "\"skin_trim\": ${trimJson(result.skinTrim)}, " +
        "\"applied_trim\": ${trimJson(result.appliedTrim)}, " +
        "\"det_w\": ${det.w}, \"det_h\": ${det.h}, " +
        "\"timings_ms\": {\"decode\": ${fmt(tDecode)}, \"correct\": ${fmt(tCorrect)}, \"oracle\": ${fmt(tOracle)}}" +
        prodJson +
        prodCornerJson +
        prodBothJson +
        "}"
      File(outDir, "$id.json").writeText(json)
      ran++
    }
    println("EvalHarnessTest: wrote $ran results to $outDir")
    assertTrue("no eval results written", ran > 0)
  }
}
