package app.tauri.capture.ml.asr

import app.tauri.capture.ml.OnnxEngine
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * T1 S3/S4: the ASR side of the on-device neural engine (same ORT 1.32.0
 * the app already uses, CPU only, intra-op min(4, procs) for the Moonshine
 * sessions and 2 for VAD and everything else — see [intraOpThreadsFor]).
 *
 * Why a separate helper instead of [OnnxEngine] itself: every ASR graph
 * with state (Silero VAD `sr`, Moonshine frontend `sample_len` /
 * `frame_count`, adapter `pos_offset`, decoder `token`) takes int64
 * tensors, and [OnnxEngine] only models float32 inputs (its
 * `TensorInput` carries a `FloatArray`; widening it is outside this
 * task's edit surfaces). The session discipline mirrors [OnnxEngine]
 * exactly: sha256 verified (streaming) before the first load, sessions
 * cached by (model id, canonical path, sha256, size, mtime), fully
 * serialized on one lock, dropped when the backing file changes, and
 * every failure surfaces as a typed [OnnxEngine.Failure] — never a
 * throw past the call site. Nothing here mentions `ai.onnxruntime`
 * types in public signatures, so callers stay loadable when ORT is
 * compiled out.
 */
internal object AsrOrt {

  /**
   * transcripcion S4: intra-op thread budget per engine id. The Moonshine
   * ASR sessions (the catalog id plus the five graphs [MoonshineAsr] runs
   * under) may use up to 4 threads (the S22 bench measured ASR t4 ~= t2,
   * never worse); VAD (`vad-silero-v5`) keeps 1-2 (here: 2, its session
   * shape never benefited) and every other id keeps 2. Pure and
   * JVM-tested. Never throws.
   */
  const val ASR_INTRA_OP_THREADS_MAX = 4

  fun intraOpThreadsFor(modelId: String): Int {
    return try {
      if (isMoonshineEngineId(modelId)) {
        minOf(
          ASR_INTRA_OP_THREADS_MAX,
          maxOf(1, Runtime.getRuntime().availableProcessors())
        )
      } else {
        OnnxEngine.DEFAULT_INTRA_OP_THREADS
      }
    } catch (_: Throwable) {
      OnnxEngine.DEFAULT_INTRA_OP_THREADS
    }
  }

  /**
   * transcripcion S4: true for the Moonshine ASR engine ids — the catalog
   * id plus the five graph ids [MoonshineAsr] runs under. Pure and
   * JVM-tested. Never throws.
   */
  fun isMoonshineEngineId(modelId: String): Boolean {
    return try {
      modelId == MoonshineAsr.MODEL_ID ||
        modelId == MoonshineAsr.ENGINE_FRONTEND ||
        modelId == MoonshineAsr.ENGINE_ENCODER ||
        modelId == MoonshineAsr.ENGINE_ADAPTER ||
        modelId == MoonshineAsr.ENGINE_CROSS_KV ||
        modelId == MoonshineAsr.ENGINE_DECODER
    } catch (_: Throwable) {
      false
    }
  }

  /** One model input: float32 ([F32]) or int64 ([I64]), row-major. */
  sealed interface OrtInput {
    val name: String
    data class F32(override val name: String, val data: FloatArray, val shape: LongArray) : OrtInput
    data class I64(override val name: String, val data: LongArray, val shape: LongArray) : OrtInput
  }

  /** One model output: float32 ([F32]) or int64 ([I64]), row-major. */
  sealed interface OrtValue {
    val shape: LongArray
    data class F32(val data: FloatArray, override val shape: LongArray) : OrtValue
    data class I64(val data: LongArray, override val shape: LongArray) : OrtValue
  }

  private data class CacheKey(
    val modelId: String,
    val path: String,
    val sha256: String,
    val length: Long,
    val lastModified: Long
  )

  private val lock = ReentrantLock()
  private val sessions = mutableMapOf<CacheKey, ai.onnxruntime.OrtSession>()
  private var env: ai.onnxruntime.OrtEnvironment? = null

  fun infer(
    modelId: String,
    modelFile: File,
    expectedSha256: String,
    inputs: List<OrtInput>,
    outputNames: List<String>
  ): OnnxEngine.Outcome<List<OrtValue>> {
    if (!OnnxEngine.isRuntimeAvailable()) {
      return OnnxEngine.Outcome.Err(
        OnnxEngine.Failure.Unavailable("onnxruntime is not packaged (entropia.neural=false?)")
      )
    }
    if (inputs.isEmpty() || outputNames.isEmpty()) {
      return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("inputs/outputNames must not be empty"))
    }
    if (modelId.isBlank()) {
      return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("modelId must not be blank"))
    }
    val canonical: String
    try {
      canonical = modelFile.canonicalPath
    } catch (t: Throwable) {
      return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("cannot access model file: ${t.message}"))
    }
    lock.withLock {
      val live = when (val s = loadSessionLocked(modelId, modelFile, expectedSha256, canonical)) {
        is OnnxEngine.Outcome.Err -> return s
        is OnnxEngine.Outcome.Ok -> s.value
      }
      return runSession(live.session, live.key, inputs, outputNames)
    }
  }

  fun release(modelId: String) {
    lock.withLock {
      try {
        sessions.entries.filter { it.key.modelId == modelId }.forEach { (k, s) ->
          closeQuietly(s)
          sessions.remove(k)
        }
      } catch (_: Throwable) {
      }
    }
  }

  fun releaseAll() {
    lock.withLock {
      try {
        sessions.values.forEach { closeQuietly(it) }
        sessions.clear()
      } catch (_: Throwable) {
      }
    }
  }

  internal fun cachedCount(): Int {
    return try {
      lock.withLock { sessions.size }
    } catch (_: Throwable) {
      0
    }
  }

  internal fun sha256Hex(file: File): String? {
    return try {
      val digest = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { stream ->
        val buf = ByteArray(1 shl 16)
        while (true) {
          val n = stream.read(buf)
          if (n <= 0) break
          digest.update(buf, 0, n)
        }
      }
      digest.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
      null
    }
  }

  // ---- internals (only reached when ORT is present) ----

  private data class LiveSession(val session: ai.onnxruntime.OrtSession, val key: CacheKey)

  private fun loadSessionLocked(
    modelId: String,
    modelFile: File,
    expectedSha256: String,
    canonical: String
  ): OnnxEngine.Outcome<LiveSession> {
    return try {
      sessions.entries.filter { !File(it.key.path).isFile }.forEach { (k, s) ->
        closeQuietly(s)
        sessions.remove(k)
      }
      if (!modelFile.isFile || !modelFile.canRead()) {
        return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("model file is not readable: $modelFile"))
      }
      val key = CacheKey(
        modelId, canonical, expectedSha256.trim().lowercase(),
        modelFile.length(), modelFile.lastModified()
      )
      var session = sessions[key]
      if (session != null) {
        val backing = File(canonical)
        if (!backing.isFile || backing.length() != key.length || backing.lastModified() != key.lastModified) {
          closeQuietly(session)
          sessions.remove(key)
          session = null
        }
      }
      if (session == null) {
        val actualSha = sha256Hex(modelFile)
          ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("cannot hash model file: $canonical"))
        if (!actualSha.equals(key.sha256, ignoreCase = true)) {
          return OnnxEngine.Outcome.Err(
            OnnxEngine.Failure.Integrity("sha256 mismatch for $modelId: expected ${key.sha256}, got $actualSha")
          )
        }
        sessions.entries.filter { it.key.modelId == modelId }.forEach { (k, s) ->
          closeQuietly(s)
          sessions.remove(k)
        }
        session = openSession(canonical, modelId)
          ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Load("could not create session for $modelId"))
        sessions[key] = session
      }
      OnnxEngine.Outcome.Ok(LiveSession(session, key))
    } catch (t: Throwable) {
      OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("inference failed for $modelId: ${t.message}", t.javaClass.name))
    }
  }

  private fun environment(): ai.onnxruntime.OrtEnvironment {
    var e = env
    if (e == null) {
      e = ai.onnxruntime.OrtEnvironment.getEnvironment()
      env = e
    }
    return e
  }

  private fun openSession(canonical: String, modelId: String): ai.onnxruntime.OrtSession? {
    return try {
      val opts = ai.onnxruntime.OrtSession.SessionOptions()
      try {
        // transcripcion S4: Moonshine scales to more threads (t4 ~= t2 on
        // the S22 bench, never worse); VAD and the rest stay at 2.
        opts.setIntraOpNumThreads(intraOpThreadsFor(modelId))
        opts.setInterOpNumThreads(1)
        opts.setExecutionMode(ai.onnxruntime.OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        opts.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
        opts.addCPU(true)
      } catch (t: Throwable) {
        try {
          opts.close()
        } catch (_: Throwable) {
        }
        throw t
      }
      try {
        environment().createSession(canonical, opts)
      } finally {
        try {
          opts.close()
        } catch (_: Throwable) {
        }
      }
    } catch (_: Throwable) {
      null
    }
  }

  private fun runSession(
    session: ai.onnxruntime.OrtSession,
    key: CacheKey,
    inputs: List<OrtInput>,
    outputNames: List<String>
  ): OnnxEngine.Outcome<List<OrtValue>> {
    val tensors = mutableListOf<ai.onnxruntime.OnnxTensor>()
    try {
      val env = environment()
      val feed = LinkedHashMap<String, ai.onnxruntime.OnnxTensor>()
      for (input in inputs) {
        val tensor = when (input) {
          is OrtInput.F32 -> {
            val expected = input.shape.fold(1L) { acc, d -> acc * d }
            if (expected != input.data.size.toLong()) {
              return OnnxEngine.Outcome.Err(
                OnnxEngine.Failure.InvalidInput(
                  "tensor ${input.name}: shape ${input.shape.toList()} needs $expected floats, got ${input.data.size}"
                )
              )
            }
            ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(input.data), input.shape)
          }
          is OrtInput.I64 -> {
            val expected = input.shape.fold(1L) { acc, d -> acc * d }
            if (expected != input.data.size.toLong()) {
              return OnnxEngine.Outcome.Err(
                OnnxEngine.Failure.InvalidInput(
                  "tensor ${input.name}: shape ${input.shape.toList()} needs $expected longs, got ${input.data.size}"
                )
              )
            }
            ai.onnxruntime.OnnxTensor.createTensor(env, LongBuffer.wrap(input.data), input.shape)
          }
        }
        tensors.add(tensor)
        feed[input.name] = tensor
      }
      session.run(feed).use { result ->
        val out = outputNames.map { name ->
          val node = try {
            result.get(name).orElse(null)
          } catch (t: Throwable) {
            return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("missing output $name for ${key.modelId}: ${t.message}"))
          }
          val tensor = node as? ai.onnxruntime.OnnxTensor
            ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("output $name for ${key.modelId} is not a tensor"))
          readOutput(tensor, name, key.modelId)
            ?: return OnnxEngine.Outcome.Err(
              OnnxEngine.Failure.Inference("output $name for ${key.modelId} is not float32/int64")
            )
        }
        return OnnxEngine.Outcome.Ok(out)
      }
    } catch (t: Throwable) {
      try {
        closeQuietly(session)
        sessions.remove(key)
      } catch (_: Throwable) {
      }
      if (t is ai.onnxruntime.OrtException) {
        return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("inference failed for ${key.modelId}: ${t.message}", "OrtException"))
      }
      return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("inference failed for ${key.modelId}: ${t.message}", t.javaClass.name))
    } finally {
      tensors.forEach { closeQuietly(it) }
    }
  }

  private fun readOutput(
    tensor: ai.onnxruntime.OnnxTensor,
    name: String,
    modelId: String
  ): OrtValue? {
    return try {
      val shape = tensor.info.shape
      val count = shape.fold(1L) { acc, d -> acc * d }.toInt()
      when (tensor.info.type) {
        ai.onnxruntime.OnnxJavaType.FLOAT -> {
          val buf = tensor.floatBuffer
          val data = FloatArray(count) { buf.get(it) }
          OrtValue.F32(data, shape)
        }
        ai.onnxruntime.OnnxJavaType.INT64 -> {
          val buf = tensor.longBuffer
          val data = LongArray(count) { buf.get(it) }
          OrtValue.I64(data, shape)
        }
        else -> null
      }
    } catch (_: Throwable) {
      null
    }
  }

  private fun closeQuietly(c: AutoCloseable) {
    try {
      c.close()
    } catch (_: Throwable) {
    }
  }
}
