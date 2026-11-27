package app.tauri.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tauri.capture.ml.DocOrientationClassifier
import app.tauri.capture.ml.DocQuadDetector
import app.tauri.capture.ml.ModelCatalog
import app.tauri.capture.ml.OnnxEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-device crop correctness for the tight agreement crops (v0.1.3).
 *
 * Runs the PRODUCTION [AutoCorrect.correct] path — the same wiring
 * [CapturePlugin] uses ([OnnxEngine] + [DocOrientationClassifier] +
 * [DocQuadDetector], CPU, 2 intra-op threads) — at crop levels 1, 3
 * and 5 ([AutoCorrect.CropPolicy.fromLevel]) over the PNGs of
 * capturas_eval and field50_eval, decoded the way [CapturePlugin]
 * decodes them (800 px detection + ~1600 px refine, EXIF baked).
 *
 * Each (set, level, image) writes one JSON to
 * `crop-check/<set>_L<level>/<id>.json` in the test app's internal
 * files dir (pulled back via `run-as cat`): quad in original-image px
 * plus normalized, decision, corner provenance, rotation and ms.
 * Skipped when models or photos are absent, so normal runs pass.
 */
@RunWith(AndroidJUnit4::class)
class MlDeviceCropTest {

  companion object {
    const val TAG = "EntropiaCropCheck"
    val LEVELS = intArrayOf(1, 3, 5)
    const val ORI_ID = "pp-lcnet-doc-ori"
    const val DQ_ID = "docquadnet-256"
  }

  private fun instr() = InstrumentationRegistry.getInstrumentation()

  private fun ctx(): Context = instr().targetContext

  private fun argOrNull(key: String): String? =
    try {
      InstrumentationRegistry.getArguments().getString(key)?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
      null
    }

  private fun resolveDir(argKey: String, extSubdir: String, tmpSubdir: String, probe: File.() -> Boolean): File? {
    val cands = listOfNotNull(
      argOrNull(argKey)?.let(::File),
      try {
        File(ctx().filesDir, extSubdir)
      } catch (_: Throwable) {
        null
      },
      try {
        ctx().getExternalFilesDir(null)?.let { File(it, extSubdir) }
      } catch (_: Throwable) {
        null
      },
      File(tmpSubdir)
    )
    return cands.firstOrNull { it.probe() }
  }

  private fun modelsDir(): File? = resolveDir(
    "modelsDir", "models", "/data/local/tmp/entropia-ml/models"
  ) { File(this, "$ORI_ID/inference.onnx").isFile }

  private fun setDir(argKey: String, subdir: String, tmpSubdir: String): File? = resolveDir(
    argKey, subdir, tmpSubdir
  ) {
    isDirectory && (listFiles { f -> f.isFile && f.name.endsWith(".png") }?.isNotEmpty() == true)
  }

  private fun photoFiles(dir: File): List<File> =
    (dir.listFiles { f -> f.isFile && f.name.endsWith(".png") }?.sortedBy { it.name } ?: emptyList())

  private fun origDims(src: File): Pair<Int, Int>? {
    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(src.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
      else Pair(bounds.outWidth, bounds.outHeight)
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Byte-for-byte mirror of the private `CapturePlugin.decodeDownscaled`:
   * power-of-two `inSampleSize` downscale to ~[longEdge] px plus EXIF
   * orientation baked into the pixels.
   */
  private fun decodeDownscaledMirrored(src: File, longEdge: Int): Bitmap? {
    return try {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(src.absolutePath, bounds)
      if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
      var sampleSize = 1
      val longest = maxOf(bounds.outWidth, bounds.outHeight)
      while (longest / (sampleSize * 2) >= longEdge) sampleSize *= 2
      val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
      var bitmap = BitmapFactory.decodeFile(src.absolutePath, opts) ?: return null
      val orientation = try {
        ExifInterface(src.absolutePath).getAttributeInt(
          ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        )
      } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
      }
      val matrix = Matrix()
      when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.preRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
          matrix.preRotate(90f)
          matrix.preScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.preRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
          matrix.preRotate(270f)
          matrix.preScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.preRotate(270f)
        else -> return bitmap
      }
      val baked = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
      if (baked !== bitmap) {
        try {
          bitmap.recycle()
        } catch (_: Exception) {
        }
      }
      baked
    } catch (_: Exception) {
      null
    } catch (_: OutOfMemoryError) {
      null
    }
  }

  private fun rounded(ms: Double): Double =
    if (!ms.isFinite()) -1.0 else Math.round(ms * 10.0) / 10.0

  @Test
  fun deviceCrop() {
    val models = modelsDir()
    Assume.assumeTrue(
      "crop models absent on device (push pp-lcnet-doc-ori + docquadnet-256)",
      models != null
    )
    models as File
    val oriFile = File(models, "$ORI_ID/inference.onnx")
    val dqFile = File(models, "$DQ_ID/docquadnet256_trained_opset17.ort")
    Assume.assumeTrue("orientation weights missing", oriFile.isFile)
    Assume.assumeTrue("corner weights missing", dqFile.isFile)

    val capturas = setDir("capturasDir", "capturas", "/data/local/tmp/entropia-ml/capturas")
    val field50 = setDir("field50Dir", "field50", "/data/local/tmp/entropia-ml/field50")
    Assume.assumeTrue(
      "crop photos absent on device (push capturas_eval + field50_eval PNGs)",
      capturas != null || field50 != null
    )

    val oriSpec = ModelCatalog.byId(ORI_ID)
    val dqSpec = ModelCatalog.byId(DQ_ID)
    Assume.assumeTrue("model catalog misses $ORI_ID", oriSpec != null)
    Assume.assumeTrue("model catalog misses $DQ_ID", dqSpec != null)
    oriSpec as app.tauri.capture.ml.ModelSpec
    dqSpec as app.tauri.capture.ml.ModelSpec
    val oriSha = oriSpec.files.firstOrNull()?.sha256 ?: ""
    val dqSha = dqSpec.files.firstOrNull()?.sha256 ?: ""
    Assume.assumeTrue("catalog has no sha for $ORI_ID", oriSha.isNotBlank())
    Assume.assumeTrue("catalog has no sha for $DQ_ID", dqSha.isNotBlank())

    val oriModel = try {
      DocOrientationClassifier(oriFile, oriSpec.id, oriSpec.version, oriSha)
    } catch (_: Throwable) {
      null
    }
    val cornerModel = try {
      DocQuadDetector(dqFile, dqSpec.id, dqSpec.version, dqSha)
    } catch (_: Throwable) {
      null
    }
    Assume.assumeTrue("could not build neural models", oriModel != null && cornerModel != null)
    oriModel as DocOrientationClassifier
    cornerModel as DocQuadDetector

    val sets = listOfNotNull(
      capturas?.let { Pair("capturas_eval", it) },
      field50?.let { Pair("field50_eval", it) }
    )
    val summary = JSONObject()
    summary.put("orientation_model", "$ORI_ID@${oriSpec.version}")
    summary.put("corner_model", "$DQ_ID@${dqSpec.version}")
    val perLevelMs = mutableMapOf<Int, MutableList<Double>>()
    for (l in LEVELS) perLevelMs[l] = mutableListOf()

    var total = 0
    for ((setName, dir) in sets) {
      for (photo in photoFiles(dir)) {
        val id = photo.nameWithoutExtension
        val orig = origDims(photo)
        val small: Bitmap?
        val big: Bitmap?
        try {
          small = decodeDownscaledMirrored(photo, AutoCorrect.MEASURE_LONG_EDGE)
          big = decodeDownscaledMirrored(photo, AutoCorrect.REFINE_LONG_EDGE)
        } catch (_: Throwable) {
          continue
        }
        if (small == null || big == null) {
          try {
            small?.recycle()
          } catch (_: Exception) {
          }
          try {
            big?.recycle()
          } catch (_: Exception) {
          }
          continue
        }
        val dw = small.width
        val dh = small.height
        if (dw <= 0 || dh <= 0) {
          try {
            small.recycle()
          } catch (_: Exception) {
          }
          try {
            big.recycle()
          } catch (_: Exception) {
          }
          continue
        }
        val det = IntArray(dw * dh)
        try {
          small.getPixels(det, 0, dw, 0, 0, dw, dh)
        } catch (_: Throwable) {
          try {
            small.recycle()
          } catch (_: Exception) {
          }
          try {
            big.recycle()
          } catch (_: Exception) {
          }
          continue
        }
        val rw = big.width
        val rh = big.height
        var ref: IntArray? = null
        if (rw > 0 && rh > 0) {
          try {
            ref = IntArray(rw * rh)
            big.getPixels(ref, 0, rw, 0, 0, rw, rh)
          } catch (_: Throwable) {
            ref = null
          }
        }
        val focalPx = try {
          ImageEdit.readFocalPixels(photo, ref?.let { rw } ?: dw, ref?.let { rh } ?: dh)
        } catch (_: Throwable) {
          null
        }
        for (level in LEVELS) {
          val policy = AutoCorrect.CropPolicy.fromLevel(level)
          val out = JSONObject()
          out.put("id", id)
          out.put("set", setName)
          out.put("level", level)
          out.put("det_w", dw)
          out.put("det_h", dh)
          if (orig != null) {
            out.put("orig_w", orig.first)
            out.put("orig_h", orig.second)
          } else {
            out.put("orig_w", JSONObject.NULL)
            out.put("orig_h", JSONObject.NULL)
          }
          if (focalPx != null) out.put("focal_px", focalPx) else out.put("focal_px", JSONObject.NULL)
          try {
            val t0 = System.nanoTime()
            val r = AutoCorrect.correct(
              det, dw, dh, focalPx,
              ref, ref?.let { rw } ?: 0, ref?.let { rh } ?: 0,
              oriModel, cornerModel, policy
            )
            val ms = (System.nanoTime() - t0) / 1e6
            perLevelMs[level]?.add(ms)
            out.put("ms", rounded(ms))
            if (r.quad != null && orig != null) {
              val (ow, oh) = orig
              val quadOrig = JSONArray()
              val quadNorm = JSONArray()
              for (p in r.quad) {
                quadNorm.put(JSONArray().put(p.x).put(p.y))
                quadOrig.put(JSONArray().put(p.x * (ow - 1)).put(p.y * (oh - 1)))
              }
              out.put("quad", quadOrig)
              out.put("quad_norm", quadNorm)
              out.put("decision", "apply")
            } else {
              out.put("quad", JSONObject.NULL)
              out.put("quad_norm", JSONObject.NULL)
              out.put("decision", "abstain")
            }
            out.put("describe", AutoCorrect.describe(r))
            out.put("confidence", r.confidence)
            out.put("straighten_degrees", r.straightenDegrees)
            out.put("rotation", r.rotationDegrees)
            out.put("orientation_source", r.orientationSource)
            out.put("orientation_probability", r.orientationProbability)
            if (r.orientationScope != null) out.put("orientation_scope", r.orientationScope)
            else out.put("orientation_scope", JSONObject.NULL)
            out.put("orientation_neural_consulted", r.orientationNeuralConsulted)
            if (r.orientationNeuralRotation != null) out.put("orientation_neural_rotation", r.orientationNeuralRotation)
            else out.put("orientation_neural_rotation", JSONObject.NULL)
            if (r.orientationNeuralProbability != null) out.put("orientation_neural_probability", r.orientationNeuralProbability)
            else out.put("orientation_neural_probability", JSONObject.NULL)
            out.put("corner_source", r.cornerSource)
            out.put("corner_model_confidence", r.cornerModelConfidence)
            if (r.cornerAgreementIoU != null) out.put("corner_agreement_iou", r.cornerAgreementIoU)
            else out.put("corner_agreement_iou", JSONObject.NULL)
            out.put("corner_outset_pct", r.cornerOutsetPct)
            out.put("corner_consulted", r.cornerConsulted)
            out.put("status", "ok")
          } catch (th: Throwable) {
            out.put("status", "error")
            out.put("error", "${th.javaClass.simpleName}: ${th.message}".take(300))
          }
          try {
            val outDir = File(ctx().filesDir, "crop-check/${setName}_L$level")
            outDir.mkdirs()
            File(outDir, "$id.json").writeText(out.toString(1))
          } catch (t: Throwable) {
            android.util.Log.e(TAG, "write failed $setName/$id L$level: ${t.message}")
          }
          total++
        }
        try {
          small.recycle()
        } catch (_: Exception) {
        }
        try {
          big.recycle()
        } catch (_: Exception) {
        }
      }
    }
    try {
      OnnxEngine.releaseAll()
    } catch (_: Throwable) {
    }
    summary.put("files", total)
    val lat = JSONObject()
    for (l in LEVELS) {
      val xs = (perLevelMs[l] ?: mutableListOf()).sorted()
      val o = JSONObject()
      if (xs.isNotEmpty()) {
        fun pct(p: Double): Double {
          val idx = (Math.ceil(p * xs.size).toInt() - 1).coerceIn(0, xs.size - 1)
          return rounded(xs[idx])
        }
        o.put("n", xs.size)
        o.put("p50_ms", pct(0.5))
        o.put("p90_ms", pct(0.9))
        o.put("min_ms", rounded(xs.first()))
        o.put("max_ms", rounded(xs.last()))
      } else {
        o.put("n", 0)
      }
      lat.put("L$l", o)
    }
    summary.put("latency_ms", lat)
    try {
      val dir = File(ctx().filesDir, "crop-check")
      dir.mkdirs()
      File(dir, "summary.json").writeText(summary.toString(1))
      android.util.Log.i(TAG, "wrote $total crop JSONs; summary: $summary")
    } catch (t: Throwable) {
      android.util.Log.e(TAG, "summary write failed: ${t.message}")
    }
  }
}
