package app.tauri.capture

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.tauri.capture.ml.DocOrientationClassifier
import app.tauri.capture.ml.ModelCatalog
import app.tauri.capture.ml.OnnxEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random

/**
 * T8 S8: on-device benchmark for the neural models and the classic
 * auto-correct pipeline (Samsung Galaxy S22 class hardware, CPU only).
 *
 * What it measures:
 * 1. Model latency with the real classes ([OnnxEngine] +
 *    [DocOrientationClassifier] for PP-LCNet doc-ori, the exact path the
 *    app uses with 2 intra-op threads), plus raw ORT sessions for
 *    DocQuadNet, PP-OCRv6 tiny det/rec, UVDoc and Silero VAD v5 with the
 *    same inputs as `scripts/ml-bench/bench_latency.py`. Per model:
 *    session load ms, first-inference ms, p50/p90 over N runs at
 *    intra-op threads 1, 2 and 4, and the memory delta
 *    ([Debug.getNativeHeapAllocatedSize] + `totalPss`) before/after load
 *    and after the runs.
 * 2. Full [AutoCorrect.correct] on the real photos in the pushed photos
 *    dir, decoded exactly the way [CapturePlugin] prepares the inputs
 *    (800 px + ~1600 px decodes with EXIF orientation baked,
 *    [ImageEdit.readFocalPixels] for the focal length), timed as classic
 *    vs classic+orientationModel with the resulting rotation/source.
 * 3. Stability/thermal: 50 consecutive full AutoCorrect+orientation runs
 *    with battery temperature/level/current, thermal status and peak PSS.
 * 4. Accelerator probes: ORT NNAPI EP once for PP-LCNet and DocQuad
 *    (`SessionOptions.addNnapi`) and XNNPACK (`addXnnpack`) — latency or
 *    the error, test-only, never production code.
 *
 * File locations (first hit wins): the `modelsDir`/`photosDir`
 * instrumentation args, then the test app's external files dir
 * (`models/`, `photos/`), then `/data/local/tmp/entropia-ml/...`.
 * The whole test is skipped ([Assume]) when the model files are absent,
 * so normal runs pass without pushed data. Photo sections degrade to a
 * recorded "skipped" entry when only photos are missing.
 *
 * Decode note: `CapturePlugin.decodeDownscaled` is private, so the test
 * mirrors it byte-for-byte ([decodeDownscaledMirrored]); the focal
 * length reuses the production [ImageEdit.readFocalPixels].
 *
 * Results go to `ml-bench/results.json` + `ml-bench/results.md` in the
 * test app's external files dir (pulled by
 * `scripts/ml-bench/device/run_device_bench.sh`) and to logcat under
 * tag `EntropiaMlBench` in ~3 KB chunks.
 */
@RunWith(AndroidJUnit4::class)
class MlDeviceBenchTest {

  companion object {
    const val TAG = "EntropiaMlBench"
    val THREADS = intArrayOf(1, 2, 4)
    const val ORI_SHA = "af9a0a4f317ff0709ce752067807f819cb15d883f8ecad89f28df1c6ee2d9c92"
  }

  private data class Mem(val nativeKb: Long, val pssKb: Int)

  private fun instr() = InstrumentationRegistry.getInstrumentation()

  private fun ctx(): Context = instr().targetContext

  private fun argOrNull(key: String): String? =
    try {
      InstrumentationRegistry.getArguments().getString(key)?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
      null
    }

  private fun resolveDir(argKey: String, extSubdir: String, tmpSubdir: String, probe: File.() -> Boolean): File? {
    // Internal filesDir first after the explicit arg: on this device the
    // app process cannot stat shell-pushed files under its own external
    // dir (EACCES-masked as missing), while its internal dir always works.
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
  ) { File(this, "pp-lcnet-doc-ori/inference.onnx").isFile }

  private fun photosDir(): File? = resolveDir(
    "photosDir", "photos", "/data/local/tmp/entropia-ml/photos"
  ) {
    isDirectory && (listFiles { f -> f.isFile && f.name.endsWith(".jpg") }?.isNotEmpty() == true)
  }

  private fun photoFiles(dir: File): List<File> =
    (dir.listFiles { f ->
      f.isFile && f.name.endsWith(".jpg") &&
        (f.name.startsWith("doc-") || f.name.startsWith("photo-"))
    }?.sortedBy { it.name } ?: emptyList())

  private fun mem(): Mem {
    val nativeKb = try {
      Debug.getNativeHeapAllocatedSize() / 1024L
    } catch (_: Throwable) {
      -1L
    }
    val pssKb = try {
      val am = ctx().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      am.getProcessMemoryInfo(intArrayOf(Process.myPid()))[0].totalPss
    } catch (_: Throwable) {
      -1
    }
    return Mem(nativeKb, pssKb)
  }

  private fun memJson(m: Mem): JSONObject = JSONObject()
    .put("native_heap_kb", m.nativeKb)
    .put("total_pss_kb", m.pssKb)

  private fun percentile(sorted: List<Double>, p: Double): Double {
    if (sorted.isEmpty()) return -1.0
    val idx = (Math.ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)
    return sorted[idx]
  }

  private fun rounded(ms: Double): Double =
    if (!ms.isFinite()) -1.0 else Math.round(ms * 10.0) / 10.0

  // ---- raw ORT latency probe ----

  private fun floatTensor(env: OrtEnvironment, rng: Random, name: String, vararg dims: Long): Pair<String, OnnxTensor> {
    var n = 1L
    for (d in dims) n *= d
    val data = FloatArray(n.toInt()) { rng.nextFloat() }
    return name to OnnxTensor.createTensor(env, FloatBuffer.wrap(data), dims)
  }

  /**
   * One raw-session latency row set (one row per thread count): load ms,
   * first-inference ms, p50/p90 over [runs], memory before/after load and
   * after the runs. The session is closed after each thread config.
   */
  private fun benchRaw(
    out: JSONArray,
    name: String,
    file: File,
    threads: IntArray,
    runs: Int,
    inputDesc: String,
    outputNames: List<String>,
    buildFeed: (OrtEnvironment, Random) -> Map<String, OnnxTensor>
  ) {
    val env = try {
      OrtEnvironment.getEnvironment()
    } catch (t: Throwable) {
      out.put(JSONObject().put("model", name).put("status", "no-ort: ${t.message}"))
      return
    }
    val rng = Random(0)
    for (t in threads) {
      val row = JSONObject()
      row.put("model", name)
      row.put("threads", t)
      row.put("runs", runs)
      row.put("input", inputDesc)
      row.put("outputs", JSONArray(outputNames))
      row.put("file_bytes", file.length())
      val before = mem()
      row.put("mem_before_load", memJson(before))
      var session: OrtSession? = null
      try {
        val opts = OrtSession.SessionOptions()
        try {
          opts.setIntraOpNumThreads(t)
          opts.setInterOpNumThreads(1)
          opts.addCPU(true)
          val t0 = System.nanoTime()
          session = env.createSession(file.absolutePath, opts)
          row.put("load_ms", rounded((System.nanoTime() - t0) / 1e6))
        } finally {
          try {
            opts.close()
          } catch (_: Throwable) {
          }
        }
        row.put("mem_after_load", memJson(mem()))
        val feed = buildFeed(env, rng)
        try {
          var t0 = System.nanoTime()
          session!!.run(feed).use { }
          row.put("first_ms", rounded((System.nanoTime() - t0) / 1e6))
          val samples = mutableListOf<Double>()
          repeat(runs) {
            t0 = System.nanoTime()
            session!!.run(feed).use { }
            samples.add((System.nanoTime() - t0) / 1e6)
          }
          samples.sort()
          row.put("p50_ms", rounded(percentile(samples, 0.5)))
          row.put("p90_ms", rounded(percentile(samples, 0.9)))
          row.put("min_ms", rounded(samples.first()))
          row.put("max_ms", rounded(samples.last()))
        } finally {
          feed.values.forEach { tensor ->
            try {
              tensor.close()
            } catch (_: Throwable) {
            }
          }
        }
        row.put("mem_after_runs", memJson(mem()))
        row.put("status", "ok")
      } catch (th: Throwable) {
        row.put("status", "error")
        row.put("error", "${th.javaClass.simpleName}: ${th.message}".take(300))
      } finally {
        try {
          session?.close()
        } catch (_: Throwable) {
        }
      }
      out.put(row)
    }
  }

  // ---- decode (mirrors the private CapturePlugin.decodeDownscaled) ----

  /**
   * Byte-for-byte mirror of `CapturePlugin.decodeDownscaled` (private
   * there, hence mirrored here and not reused): power-of-two
   * `inSampleSize` downscale to ~[longEdge] px plus EXIF orientation
   * baked into the pixels.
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

  private fun exifOrientation(src: File): Int = try {
    ExifInterface(src.absolutePath).getAttributeInt(
      ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
    )
  } catch (_: Exception) {
    -1
  }

  private data class Decoded(val pixels: IntArray, val w: Int, val h: Int)

  private fun toPixels(b: Bitmap): Decoded {
    val w = b.width
    val h = b.height
    val px = IntArray(w * h)
    b.getPixels(px, 0, w, 0, 0, w, h)
    return Decoded(px, w, h)
  }

  // ---- battery / thermal ----

  private fun thermalName(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "NONE"
    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
    PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
    PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
    PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
    else -> "UNKNOWN($status)"
  }

  private fun batteryJson(): JSONObject {
    val o = JSONObject()
    try {
      val bm = ctx().getSystemService(Context.BATTERY_SERVICE) as BatteryManager
      val intent = try {
        ctx().registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
      } catch (_: Throwable) {
        null
      }
      val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
      o.put("temp_c", if (tempTenths != null && tempTenths != Int.MIN_VALUE) tempTenths / 10.0 else JSONObject.NULL)
      val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
      val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
      o.put("level_pct", if (level >= 0 && scale > 0) (100 * level / scale) else JSONObject.NULL)
      val voltMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
      o.put("voltage_mv", if (voltMv > 0) voltMv else JSONObject.NULL)
      val currentUa = try {
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
      } catch (_: Throwable) {
        Int.MIN_VALUE
      }
      o.put("current_ua", if (currentUa != Int.MIN_VALUE) currentUa else JSONObject.NULL)
      val thermal = if (Build.VERSION.SDK_INT >= 29) {
        try {
          val pm = ctx().getSystemService(Context.POWER_SERVICE) as PowerManager
          pm.currentThermalStatus
        } catch (_: Throwable) {
          -1
        }
      } else {
        -1
      }
      o.put("thermal_status", if (thermal >= 0) thermalName(thermal) else JSONObject.NULL)
    } catch (t: Throwable) {
      o.put("error", "${t.javaClass.simpleName}: ${t.message}".take(200))
    }
    return o
  }

  // ---- main test ----

  @Test
  fun deviceBench() {
    // Pre-assume diagnostics: log every candidate dir so a skip is diagnosable from logcat.
    try {
      val diag = JSONObject()
      diag.put("arg_modelsDir", argOrNull("modelsDir") ?: JSONObject.NULL)
      diag.put("arg_photosDir", argOrNull("photosDir") ?: JSONObject.NULL)
      diag.put("ext_root", try { ctx().getExternalFilesDir(null)?.absolutePath } catch (t: Throwable) { "err:${t.message}" })
      for (p in listOf(
        argOrNull("modelsDir"),
        try { ctx().getExternalFilesDir(null)?.let { File(it, "models").absolutePath } } catch (_: Throwable) { null },
        "/data/local/tmp/entropia-ml/models"
      )) {
        if (p == null) continue
        val f = File(p, "pp-lcnet-doc-ori/inference.onnx")
        diag.put("probe $p", "exists=${File(p).exists()} model=${f.isFile} readable=${f.canRead()} len=${f.length()}")
      }
      Log.i(TAG, "dirs: $diag")
    } catch (t: Throwable) {
      Log.i(TAG, "diag failed: ${t.message}")
    }
    val models = modelsDir()
    Assume.assumeTrue(
      "ml models absent on device (push them via scripts/ml-bench/device/run_device_bench.sh)",
      models != null
    )
    models as File
    val root = JSONObject()

    // Environment.
    val env = JSONObject()
    env.put("model", try { Build.MODEL } catch (_: Throwable) { "?" })
    env.put("manufacturer", try { Build.MANUFACTURER } catch (_: Throwable) { "?" })
    env.put("android_release", try { Build.VERSION.RELEASE } catch (_: Throwable) { "?" })
    env.put("sdk_int", Build.VERSION.SDK_INT)
    env.put("abi", try { Build.SUPPORTED_ABIS.joinToString(",") } catch (_: Throwable) { "?" })
    env.put("total_ram_mb", try {
      val am = ctx().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
      val mi = ActivityManager.MemoryInfo()
      am.getMemoryInfo(mi)
      mi.totalMem / (1024 * 1024)
    } catch (_: Throwable) {
      -1
    })
    env.put("ort_runtime_available", try { OnnxEngine.isRuntimeAvailable() } catch (_: Throwable) { false })
    env.put("app_threads_note", "app uses intra-op 2 / inter-op 1 (OnnxEngine); raw rows cover 1, 2, 4")
    root.put("device", env)
    root.put(
      "decode_note",
      "CapturePlugin.decodeDownscaled is private: mirrored in decodeDownscaledMirrored; " +
        "focal length reuses production ImageEdit.readFocalPixels"
    )

    val latency = JSONArray()

    // 1a. PP-LCNet through the real classes (OnnxEngine + classifier, app config = 2 threads).
    val spec = ModelCatalog.byId("pp-lcnet-doc-ori")
    val oriFile = File(models, "pp-lcnet-doc-ori/inference.onnx")
    if (spec != null && oriFile.isFile) {
      val clfRow = JSONObject()
      clfRow.put("model", "pp-lcnet-doc-ori")
      clfRow.put("path", "real classes (OnnxEngine + DocOrientationClassifier)")
      clfRow.put("threads", 2)
      clfRow.put("file_bytes", oriFile.length())
      clfRow.put("mem_before_load", memJson(mem()))
      try {
        val clf = DocOrientationClassifier(
          modelFile = oriFile,
          modelId = spec.id,
          modelVersion = spec.version,
          modelSha256 = spec.files.firstOrNull()?.sha256 ?: ORI_SHA
        )
        val w = 640
        val h = 480
        val rng = Random(1)
        val argb = IntArray(w * h) { i ->
          val x = i % w
          val y = i / w
          (0xFF shl 24) or ((rng.nextInt(256) + x + y) % 256 shl 16) or
            ((rng.nextInt(256) + 2 * x) % 256 shl 8) or ((rng.nextInt(256) + 2 * y) % 256)
        }
        var t0 = System.nanoTime()
        val first = clf.predict(argb, w, h)
        clfRow.put("first_ms", rounded((System.nanoTime() - t0) / 1e6))
        clfRow.put("first_probability", first?.probability ?: JSONObject.NULL)
        clfRow.put("mem_after_load", memJson(mem()))
        val samples = mutableListOf<Double>()
        repeat(10) {
          t0 = System.nanoTime()
          clf.predict(argb, w, h)
          samples.add((System.nanoTime() - t0) / 1e6)
        }
        samples.sort()
        clfRow.put("runs", 10)
        clfRow.put("p50_ms", rounded(percentile(samples, 0.5)))
        clfRow.put("p90_ms", rounded(percentile(samples, 0.9)))
        clfRow.put("mem_after_runs", memJson(mem()))
        clfRow.put("status", "ok")
      } catch (th: Throwable) {
        clfRow.put("status", "error")
        clfRow.put("error", "${th.javaClass.simpleName}: ${th.message}".take(300))
      }
      latency.put(clfRow)

      // 1b. PP-LCNet raw session at 1/2/4 threads (same input as bench_latency.py).
      benchRaw(latency, "pp-lcnet-doc-ori", oriFile, THREADS, 10, "x [1,3,224,224]",
        listOf("fetch_name_0")) { e, rng ->
        mapOf(floatTensor(e, rng, "x", 1, 3, 224, 224))
      }
    } else {
      latency.put(JSONObject().put("model", "pp-lcnet-doc-ori").put("status", "file-or-catalog-missing"))
    }

    // 1c. Raw sessions for the remaining candidates (inputs as in bench_latency.py).
    val dqFile = File(models, "docquadnet-256/docquadnet256_trained_opset17.ort")
    if (dqFile.isFile) {
      benchRaw(latency, "docquadnet-256", dqFile, THREADS, 10, "input [1,3,256,256]",
        listOf("corner_heatmaps", "mask_logits")) { e, rng ->
        mapOf(floatTensor(e, rng, "input", 1, 3, 256, 256))
      }
    } else {
      latency.put(JSONObject().put("model", "docquadnet-256").put("status", "file-missing"))
    }
    val detFile = File(models, "pp-ocrv6-tiny-det/inference.onnx")
    if (detFile.isFile) {
      benchRaw(latency, "pp-ocrv6-tiny-det", detFile, THREADS, 5, "x [1,3,960,736]",
        listOf("fetch_name_0")) { e, rng ->
        mapOf(floatTensor(e, rng, "x", 1, 3, 960, 736))
      }
    } else {
      latency.put(JSONObject().put("model", "pp-ocrv6-tiny-det").put("status", "file-missing"))
    }
    val recFile = File(models, "pp-ocrv6-tiny-rec/inference.onnx")
    if (recFile.isFile) {
      benchRaw(latency, "pp-ocrv6-tiny-rec", recFile, THREADS, 5, "x [8,3,48,320]",
        listOf("fetch_name_0")) { e, rng ->
        mapOf(floatTensor(e, rng, "x", 8, 3, 48, 320))
      }
    } else {
      latency.put(JSONObject().put("model", "pp-ocrv6-tiny-rec").put("status", "file-missing"))
    }
    val uvFile = File(models, "uvdoc/inference.onnx")
    if (uvFile.isFile) {
      benchRaw(latency, "uvdoc", uvFile, THREADS, 5, "image [1,3,712,488]",
        listOf("fetch_name_0")) { e, rng ->
        mapOf(floatTensor(e, rng, "image", 1, 3, 712, 488))
      }
    } else {
      latency.put(JSONObject().put("model", "uvdoc").put("status", "file-missing"))
    }
    val vadFile = File(models, "silero-vad-v5/silero_vad.onnx")
    if (vadFile.isFile) {
      benchRaw(latency, "silero-vad-v5", vadFile, THREADS, 100, "input [1,512] + state [2,1,128] + sr int64",
        listOf("output", "stateN")) { e, rng ->
        val feed = LinkedHashMap<String, OnnxTensor>()
        // R3-003: build the input tensor ONCE — the old code called
        // floatTensor twice (key from one tensor, value from another)
        // and leaked the first tensor (benchRaw only closes values).
        val (inputName, inputTensor) = floatTensor(e, rng, "input", 1, 512)
        feed[inputName] = inputTensor
        val (sn, st) = floatTensor(e, rng, "state", 2, 1, 128)
        feed[sn] = st
        feed["sr"] = OnnxTensor.createTensor(e, LongBuffer.wrap(longArrayOf(16000L)), longArrayOf())
        feed
      }
    } else {
      latency.put(JSONObject().put("model", "silero-vad-v5").put("status", "file-missing"))
    }
    root.put("latency", latency)

    // 2. Full AutoCorrect on the real photos: classic vs classic+orientationModel.
    val photos = photosDir()
    val acRows = JSONArray()
    var neuralForStability: DocOrientationClassifier? = null
    if (photos != null && spec != null && oriFile.isFile) {
      neuralForStability = try {
        DocOrientationClassifier(
          oriFile, spec.id, spec.version, spec.files.firstOrNull()?.sha256 ?: ORI_SHA
        )
      } catch (_: Throwable) {
        null
      }
      val clf = neuralForStability
      for (photo in photoFiles(photos)) {
        val row = JSONObject()
        row.put("file", photo.name)
        row.put("bytes", photo.length())
        row.put("exif_orientation", exifOrientation(photo))
        try {
          val small = decodeDownscaledMirrored(photo, AutoCorrect.MEASURE_LONG_EDGE)
          val big = decodeDownscaledMirrored(photo, AutoCorrect.REFINE_LONG_EDGE)
          if (small == null) {
            row.put("status", "decode-failed")
            acRows.put(row)
            continue
          }
          val d = toPixels(small)
          var ref: Decoded? = null
          if (big != null && big.width > 0 && big.height > 0) {
            ref = toPixels(big)
          }
          val focalPx = try {
            ImageEdit.readFocalPixels(photo, ref?.w ?: d.w, ref?.h ?: d.h)
          } catch (_: Throwable) {
            null
          }
          row.put("w800", d.w)
          row.put("h800", d.h)
          row.put("w1600", ref?.w ?: JSONObject.NULL)
          row.put("h1600", ref?.h ?: JSONObject.NULL)
          row.put("focal_px", focalPx ?: JSONObject.NULL)
          var t0 = System.nanoTime()
          val classic = AutoCorrect.correct(
            d.pixels, d.w, d.h, focalPx, ref?.pixels, ref?.w ?: 0, ref?.h ?: 0, null
          )
          row.put("classic_ms", rounded((System.nanoTime() - t0) / 1e6))
          row.put("classic_rotation", classic.rotationDegrees)
          row.put("classic_source", classic.orientationSource)
          row.put("classic_confidence", rounded(classic.confidence * 1000.0) / 1000.0)
          row.put("classic_quad", classic.quad != null)
          if (clf != null && ref != null) {
            t0 = System.nanoTime()
            val neural = AutoCorrect.correct(
              d.pixels, d.w, d.h, focalPx, ref.pixels, ref.w, ref.h, clf
            )
            row.put("neural_ms", rounded((System.nanoTime() - t0) / 1e6))
            row.put("neural_rotation", neural.rotationDegrees)
            row.put("neural_source", neural.orientationSource)
            row.put("neural_probability", rounded(neural.orientationProbability * 1000.0) / 1000.0)
            row.put("neural_confidence", rounded(neural.confidence * 1000.0) / 1000.0)
            row.put("neural_quad", neural.quad != null)
            row.put("describe", AutoCorrect.describe(neural))
          } else {
            row.put("neural_ms", JSONObject.NULL)
            row.put("note", "orientation model unavailable")
          }
          row.put("status", "ok")
          try {
            small.recycle()
          } catch (_: Throwable) {
          }
          try {
            big?.recycle()
          } catch (_: Throwable) {
          }
        } catch (th: Throwable) {
          row.put("status", "error")
          row.put("error", "${th.javaClass.simpleName}: ${th.message}".take(300))
        }
        acRows.put(row)
      }
    } else {
      acRows.put(
        JSONObject().put("status", "skipped")
          .put("reason", if (photos == null) "no photos on device" else "no orientation model")
      )
    }
    root.put("autocorrect", acRows)

    // 3. Stability/thermal: 50 consecutive full AutoCorrect+orientation runs.
    val stab = JSONObject()
    val battStart = batteryJson()
    stab.put("battery_start", battStart)
    stab.put("pss_start_kb", mem().pssKb)
    val runMs = mutableListOf<Double>()
    var failures = 0
    val errors = JSONArray()
    var peakPss = 0
    if (photos != null && neuralForStability != null) {
      val list = photoFiles(photos)
      if (list.isNotEmpty()) {
        val clf = neuralForStability
        for (i in 0 until 50) {
          val photo = list[i % list.size]
          try {
            val t0 = System.nanoTime()
            val small = decodeDownscaledMirrored(photo, AutoCorrect.MEASURE_LONG_EDGE)
            val big = decodeDownscaledMirrored(photo, AutoCorrect.REFINE_LONG_EDGE)
            if (small == null || big == null) {
              failures++
              errors.put(JSONObject().put("run", i).put("error", "decode-failed ${photo.name}"))
              try {
                small?.recycle()
              } catch (_: Throwable) {
              }
              try {
                big?.recycle()
              } catch (_: Throwable) {
              }
              continue
            }
            val d = toPixels(small)
            val ref = toPixels(big)
            val focalPx = try {
              ImageEdit.readFocalPixels(photo, ref.w, ref.h)
            } catch (_: Throwable) {
              null
            }
            AutoCorrect.correct(d.pixels, d.w, d.h, focalPx, ref.pixels, ref.w, ref.h, clf)
            runMs.add((System.nanoTime() - t0) / 1e6)
            try {
              small.recycle()
            } catch (_: Throwable) {
            }
            try {
              big.recycle()
            } catch (_: Throwable) {
            }
          } catch (th: Throwable) {
            failures++
            if (errors.length() < 10) {
              errors.put(JSONObject().put("run", i).put("error", "${th.javaClass.simpleName}: ${th.message}".take(200)))
            }
            if (th is OutOfMemoryError) break
          }
          if (i % 5 == 4) {
            try {
              peakPss = maxOf(peakPss, mem().pssKb)
            } catch (_: Throwable) {
            }
          }
        }
      } else {
        stab.put("note", "no photos")
      }
    } else {
      stab.put("note", "skipped: no photos or no orientation model")
    }
    runMs.sort()
    stab.put("runs", 50)
    stab.put("completed", runMs.size)
    stab.put("failures", failures)
    stab.put("errors", errors)
    if (runMs.isNotEmpty()) {
      stab.put("p50_ms", rounded(percentile(runMs, 0.5)))
      stab.put("p90_ms", rounded(percentile(runMs, 0.9)))
      stab.put("min_ms", rounded(runMs.first()))
      stab.put("max_ms", rounded(runMs.last()))
    }
    try {
      peakPss = maxOf(peakPss, mem().pssKb)
    } catch (_: Throwable) {
    }
    stab.put("peak_pss_kb", peakPss)
    stab.put("battery_end", batteryJson())
    stab.put("pss_end_kb", mem().pssKb)
    root.put("stability", stab)

    // 4. Accelerator probes (test-only): NNAPI once + XNNPACK for PP-LCNet and DocQuad.
    val acc = JSONArray()
    fun epProbe(model: String, file: File, ep: String, inputDesc: String, buildFeed: (OrtEnvironment, Random) -> Map<String, OnnxTensor>) {
      val row = JSONObject()
      row.put("model", model)
      row.put("ep", ep)
      row.put("input", inputDesc)
      var session: OrtSession? = null
      try {
        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        try {
          opts.setIntraOpNumThreads(2)
          opts.setInterOpNumThreads(1)
          if (ep == "nnapi") {
            opts.addNnapi()
          } else {
            opts.addXnnpack(mapOf("intra_op_num_threads" to "2"))
          }
          val t0 = System.nanoTime()
          session = env.createSession(file.absolutePath, opts)
          row.put("load_ms", rounded((System.nanoTime() - t0) / 1e6))
        } finally {
          try {
            opts.close()
          } catch (_: Throwable) {
          }
        }
        val feed = buildFeed(env, Random(0))
        try {
          val t0 = System.nanoTime()
          session!!.run(feed).use { }
          row.put("infer_ms", rounded((System.nanoTime() - t0) / 1e6))
          row.put("status", "ok")
        } finally {
          feed.values.forEach { tensor ->
            try {
              tensor.close()
            } catch (_: Throwable) {
            }
          }
        }
      } catch (th: Throwable) {
        row.put("status", "error")
        row.put("error", "${th.javaClass.simpleName}: ${th.message}".take(300))
      } finally {
        try {
          session?.close()
        } catch (_: Throwable) {
        }
      }
      acc.put(row)
    }
    if (oriFile.isFile) {
      epProbe("pp-lcnet-doc-ori", oriFile, "nnapi", "x [1,3,224,224]") { e, rng ->
        mapOf(floatTensor(e, rng, "x", 1, 3, 224, 224))
      }
      epProbe("pp-lcnet-doc-ori", oriFile, "xnnpack", "x [1,3,224,224]") { e, rng ->
        mapOf(floatTensor(e, rng, "x", 1, 3, 224, 224))
      }
    }
    if (dqFile.isFile) {
      epProbe("docquadnet-256", dqFile, "nnapi", "input [1,3,256,256]") { e, rng ->
        mapOf(floatTensor(e, rng, "input", 1, 3, 256, 256))
      }
      epProbe("docquadnet-256", dqFile, "xnnpack", "input [1,3,256,256]") { e, rng ->
        mapOf(floatTensor(e, rng, "input", 1, 3, 256, 256))
      }
    }
    root.put("accelerators", acc)
    root.put("accelerator_note", "probes are test-only; production stays CPU-only (D1)")

    try {
      OnnxEngine.releaseAll()
    } catch (_: Throwable) {
    }

    // ---- write results.json + results.md, mirror to logcat ----
    val pretty = root.toString(1)
    val md = renderMarkdown(root)
    // Internal filesDir is the primary output: always writable by the
    // app (host pulls it back via `run-as cat`). External is best-effort.
    val outDirs = listOfNotNull(
      try {
        val d = File(ctx().filesDir, "ml-bench")
        d.mkdirs()
        d
      } catch (_: Throwable) {
        null
      },
      try {
        val d = File(ctx().getExternalFilesDir(null), "ml-bench")
        d.mkdirs()
        d
      } catch (_: Throwable) {
        null
      }
    )
    for (outDir in outDirs) {
      try {
        File(outDir, "results.json").writeText(pretty)
        File(outDir, "results.md").writeText(md)
        Log.i(TAG, "wrote ${outDir.absolutePath}/results.json + results.md")
      } catch (t: Throwable) {
        Log.e(TAG, "write failed ${outDir.absolutePath}: ${t.message}")
      }
    }
    var i = 0
    while (i < pretty.length) {
      Log.i(TAG, "JSON[${i / 3000}]:" + pretty.substring(i, minOf(i + 3000, pretty.length)))
      i += 3000
    }
    Log.i(TAG, "MD:\n$md")
  }

  private fun renderMarkdown(root: JSONObject): String {
    val sb = StringBuilder()
    sb.append("# T8 on-device benchmark (S8)\n\n")
    val dev = root.optJSONObject("device")
    if (dev != null) {
      sb.append("- device: ${dev.optString("manufacturer")} ${dev.optString("model")}, " +
        "Android ${dev.optString("android_release")} (SDK ${dev.optInt("sdk_int")})\n")
      sb.append("- abi: ${dev.optString("abi")}\n")
      sb.append("- total RAM: ${dev.optLong("total_ram_mb")} MB\n")
      sb.append("- ORT runtime available: ${dev.optBoolean("ort_runtime_available")}\n")
      sb.append("- ${dev.optString("app_threads_note")}\n")
      sb.append("- ${root.optString("decode_note")}\n\n")
    }
    sb.append("## 1. Model latency (ms)\n\n")
    sb.append("| model | threads | load | first | p50 | p90 | runs | file bytes | status |\n")
    sb.append("|---|---|---|---|---|---|---|---|---|\n")
    val lat = root.optJSONArray("latency")
    if (lat != null) {
      for (k in 0 until lat.length()) {
        val r = lat.getJSONObject(k)
        sb.append("| ${r.optString("model")} | ${r.optInt("threads", -1).let { if (it < 0) "app(2)" else "$it" }} " +
          "| ${num(r, "load_ms")} | ${num(r, "first_ms")} | ${num(r, "p50_ms")} | ${num(r, "p90_ms")} " +
          "| ${r.optInt("runs", 0)} | ${r.optLong("file_bytes", 0)} | ${r.optString("status")}${err(r)} |\n")
      }
    }
    sb.append("\nMemory columns (native_heap_kb / total_pss_kb) are in results.json " +
      "as mem_before_load / mem_after_load / mem_after_runs.\n\n")
    sb.append("## 2. AutoCorrect on real photos (ms)\n\n")
    sb.append("| file | classic | neural | rotation | source | prob | quad |\n")
    sb.append("|---|---|---|---|---|---|---|\n")
    val ac = root.optJSONArray("autocorrect")
    if (ac != null) {
      for (k in 0 until ac.length()) {
        val r = ac.getJSONObject(k)
        if (!r.has("file")) {
          sb.append("| (${r.optString("status")}: ${r.optString("reason")}) | | | | | | |\n")
          continue
        }
        sb.append("| ${r.optString("file")} | ${num(r, "classic_ms")} | ${num(r, "neural_ms")} " +
          "| ${r.optInt("neural_rotation", r.optInt("classic_rotation", -1))} " +
          "| ${r.optString("neural_source", r.optString("classic_source"))} " +
          "| ${num(r, "neural_probability")} | ${r.optBoolean("neural_quad", false)} |\n")
      }
    }
    sb.append("\n## 3. Stability / thermal (50 runs)\n\n")
    val st = root.optJSONObject("stability")
    if (st != null) {
      sb.append("- completed: ${st.optInt("completed", 0)}/50, failures: ${st.optInt("failures", -1)}\n")
      sb.append("- p50 ${num(st, "p50_ms")} ms, p90 ${num(st, "p90_ms")} ms, " +
        "min ${num(st, "min_ms")} ms, max ${num(st, "max_ms")} ms\n")
      sb.append("- peak PSS: ${st.optInt("peak_pss_kb", -1)} KB\n")
      sb.append("- battery start: ${battLine(st.optJSONObject("battery_start"))}\n")
      sb.append("- battery end: ${battLine(st.optJSONObject("battery_end"))}\n")
    }
    sb.append("\n## 4. Accelerator probes (test-only)\n\n")
    sb.append("| model | EP | load ms | infer ms | status |\n")
    sb.append("|---|---|---|---|---|\n")
    val ep = root.optJSONArray("accelerators")
    if (ep != null) {
      for (k in 0 until ep.length()) {
        val r = ep.getJSONObject(k)
        sb.append("| ${r.optString("model")} | ${r.optString("ep")} | ${num(r, "load_ms")} " +
          "| ${num(r, "infer_ms")} | ${r.optString("status")}${err(r)} |\n")
      }
    }
    sb.append("\n${root.optString("accelerator_note")}\n")
    return sb.toString()
  }

  private fun num(o: JSONObject, key: String): String =
    if (o.isNull(key)) "-" else o.optDouble(key, Double.NaN).let { if (it.isNaN()) "-" else "$it" }

  private fun err(o: JSONObject): String =
    if (o.has("error")) " ${(o.optString("error")).take(120)}" else ""

  private fun battLine(o: JSONObject?): String {
    if (o == null) return "-"
    fun g(k: String) = if (o.isNull(k)) "-" else o.optString(k)
    return "temp ${g("temp_c")} C, level ${g("level_pct")} %, voltage ${g("voltage_mv")} mV, " +
      "current ${g("current_ua")} uA, thermal ${g("thermal_status")}"
  }
}
