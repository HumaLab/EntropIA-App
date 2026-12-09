package app.tauri.capture.ml

import app.tauri.capture.ml.diar.SpeakerDiarizer
import java.io.File
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * T5 S4: the single on-device neural engine (D1): ONNX Runtime Android,
 * CPU only (no NNAPI), intra-op threads = 2 by default ([DEFAULT_INTRA_OP_THREADS]),
 * inter-op = 1. T47 S4 lets the OCR sessions (ocr-det, ocr-rec) use more
 * intra-op threads ([intraOpThreadsFor]); transcripcion S4 extends the
 * same budget to the diarization sessions, and to the Moonshine ASR
 * sessions (see [AsrOrt.intraOpThreadsFor]). VAD keeps 1-2 and every
 * other model keeps 2.
 *
 * - Sessions load lazily from model files ([infer] validates the sha256
 *   before the first load) and are cached by (model id, canonical path,
 *   sha256, size, mtime); [release]/[releaseAll] close them to free memory
 *   (called on trimMemory/idle by the plugin later). A cached session is
 *   reused only while its backing file still matches the key, so an
 *   update swap that deletes the legacy weights can never keep serving
 *   the old session under the new revision (R3-002).
 * - All access is serialized through one lock, so two inferences never
 *   run concurrently and a release cannot race a run.
 * - ORT is an optional dependency (`entropia.neural=false` builds it as
 *   compileOnly): [isRuntimeAvailable] guards every entry with
 *   `Class.forName` and every failure surfaces as a typed [Failure] —
 *   nothing ORT-related is ever thrown into callers like AutoCorrect.
 * - The public signatures never mention `ai.onnxruntime` types, so
 *   merely loading this object cannot trigger `NoClassDefFoundError`
 *   when ORT is absent; the ORT classes resolve only inside the guarded
 *   method bodies.
 */
object OnnxEngine {

  /** Typed engine failure: callers branch, never catch. */
  sealed class Failure(val reason: String) {
    /** ORT classes are not on the classpath (`entropia.neural=false`). */
    class Unavailable(reason: String) : Failure(reason)

    /** The model file is missing, unreadable, or the request malformed. */
    class InvalidInput(reason: String) : Failure(reason)

    /** The file's sha256 does not match the catalogued weights. */
    class Integrity(reason: String) : Failure(reason)

    /** Session creation / model load failed. */
    class Load(reason: String, val cause: String? = null) : Failure(reason)

    /** Inference failed (bad tensor, runtime error, ...). */
    class Inference(reason: String, val cause: String? = null) : Failure(reason)
  }

  /** Outcome of an engine call: [Ok] with the value or [Err] with why. */
  sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Err(val failure: Failure) : Outcome<Nothing>
  }

  /** One float32 input tensor (row-major, e.g. NCHW). */
  data class TensorInput(val name: String, val data: FloatArray, val shape: LongArray)

  /** One float32 output tensor (flattened row-major + shape). */
  data class TensorOutput(val data: FloatArray, val shape: LongArray)

  /**
   * transcripcion S4: intra-op thread budget per engine id. The OCR sessions
   * (`ocr`, `ocr-det`, `ocr-rec`) may use up to 4 threads (the S22 in
   * L97 spent ~0.26-0.38 s/line with 2 threads and one inference per
   * line; desktop T47 measures 1.2-1.7x on rec going 2 -> 4), and so may
   * the diarization sessions: the S22 bench measured diarization clearly
   * best with 4 threads (RTF 0.35-0.54 vs 0.68-0.74 at 2). VAD and every
   * other model keep exactly 2, so their behavior (and session bytes)
   * stays bit identical. Pure and JVM-tested. Never throws. Thread count
   * is a pure function of the engine id, so the session cache key needs
   * no thread field.
   */
  const val DEFAULT_INTRA_OP_THREADS = 2
  const val OCR_INTRA_OP_THREADS_MAX = 4

  /** transcripcion S4: catalog ids of the two diarization nets. */
  const val DIAR_SEG_CATALOG_ID = "diar-pyannote-seg-3"
  const val DIAR_EMB_CATALOG_ID = "diar-wespeaker-resnet34"

  fun intraOpThreadsFor(modelId: String): Int {
    return try {
      if (OcrEngine.isOcrEngineId(modelId) || isDiarEngineId(modelId)) {
        minOf(
          OCR_INTRA_OP_THREADS_MAX,
          maxOf(1, Runtime.getRuntime().availableProcessors())
        )
      } else {
        DEFAULT_INTRA_OP_THREADS
      }
    } catch (_: Throwable) {
      DEFAULT_INTRA_OP_THREADS
    }
  }

  /**
   * transcripcion S4: true for the diarization engine ids — both the
   * catalog ids and the `diar-seg`/`diar-emb` ids [SpeakerDiarizer] runs
   * under. Pure and JVM-tested. Never throws.
   */
  fun isDiarEngineId(modelId: String): Boolean {
    return try {
      modelId == DIAR_SEG_CATALOG_ID || modelId == DIAR_EMB_CATALOG_ID ||
        modelId == SpeakerDiarizer.SEG_MODEL_ID || modelId == SpeakerDiarizer.EMB_MODEL_ID
    } catch (_: Throwable) {
      false
    }
  }

  /** Size and mtime make a replaced file miss the cache and be re-hashed. */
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

  /**
   * True when the ORT classes load. Never throws, even when ORT was
   * compiled out (`entropia.neural=false`).
   */
  fun isRuntimeAvailable(): Boolean {
    return try {
      Class.forName("ai.onnxruntime.OrtEnvironment")
      true
    } catch (_: Throwable) {
      false
    }
  }

  /**
   * Runs one inference, loading and caching the session on first use.
   * The file's sha256 is verified (streaming) before any load; a cached
   * session is reused only when id, canonical path and sha256 all match.
   * Fully serialized: concurrent callers queue on the engine lock. A cached
   * session is reused only when the backing file still matches the full
   * key (id, canonical path, sha256, size, mtime); a swapped or deleted
   * file misses the cache and re-hashes.
   */
  fun infer(
    modelId: String,
    modelFile: File,
    expectedSha256: String,
    inputs: List<TensorInput>,
    outputNames: List<String>
  ): Outcome<List<TensorOutput>> {
    if (!isRuntimeAvailable()) {
      return Outcome.Err(Failure.Unavailable("onnxruntime is not packaged (entropia.neural=false?)"))
    }
    if (inputs.isEmpty() || outputNames.isEmpty()) {
      return Outcome.Err(Failure.InvalidInput("inputs/outputNames must not be empty"))
    }
    if (modelId.isBlank()) {
      return Outcome.Err(Failure.InvalidInput("modelId must not be blank"))
    }
    val canonical: String
    try {
      canonical = modelFile.canonicalPath
    } catch (t: Throwable) {
      return Outcome.Err(Failure.InvalidInput("cannot access model file: ${t.message}"))
    }
    lock.withLock {
      val live = when (val s = loadSessionLocked(modelId, modelFile, expectedSha256, canonical)) {
        is Outcome.Err -> return s
        is Outcome.Ok -> s.value
      }
      return runSession(live.session, live.key, inputs, outputNames)
    }
  }

  /**
   * T48 S4/S8: run one inference and consume the first output in
   * place. The [consume] callback runs while the output tensor is
   * still alive (inside the ORT result scope) and receives the
   * tensor's native float buffer plus its shape; the result — and
   * the tensor — is closed right after [consume] returns, so the
   * output is never copied into a Java `FloatArray`. Reads inside
   * [consume] must be absolute (`buffer.get(i)`): position/limit are
   * the tensor's business.
   *
   * Narrow API for the OCR rec path (T48 L102: the batched rec output
   * `[N,T,18710]` copied to a `FloatArray` threw `OutOfMemoryError`
   * on the S22, whose Java heap growth is capped at 256 MB): the
   * greedy CTC argmax/blank-collapse runs straight over the native
   * buffer, so the ~61-76 MB Java copy — plus the equally large
   * nested arrays `OnnxTensor.value` builds and the per-row slices —
   * never hits the Java heap. Every other model keeps [infer]
   * unchanged. Like [infer]: lazily loads and caches the session,
   * fully serialized on the engine lock, and never throws — a
   * throwing [consume] surfaces as `Failure.Inference` (the session
   * stays cached: the failure is the consumer's, not ORT's).
   */
  fun <T> inferWithFirstOutput(
    modelId: String,
    modelFile: File,
    expectedSha256: String,
    inputs: List<TensorInput>,
    outputName: String,
    consume: (buffer: FloatBuffer, shape: LongArray) -> T
  ): Outcome<T> {
    if (!isRuntimeAvailable()) {
      return Outcome.Err(Failure.Unavailable("onnxruntime is not packaged (entropia.neural=false?)"))
    }
    if (inputs.isEmpty() || outputName.isBlank()) {
      return Outcome.Err(Failure.InvalidInput("inputs/outputName must not be empty"))
    }
    if (modelId.isBlank()) {
      return Outcome.Err(Failure.InvalidInput("modelId must not be blank"))
    }
    val canonical: String
    try {
      canonical = modelFile.canonicalPath
    } catch (t: Throwable) {
      return Outcome.Err(Failure.InvalidInput("cannot access model file: ${t.message}"))
    }
    lock.withLock {
      val live = when (val s = loadSessionLocked(modelId, modelFile, expectedSha256, canonical)) {
        is Outcome.Err -> return s
        is Outcome.Ok -> s.value
      }
      return runSessionFirstOutput(live.session, live.key, inputs, outputName, consume)
    }
  }

  /**
   * Closes and drops every cached session registered under [modelId].
   * Never throws.
   */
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

  /**
   * Closes and drops every cached session (memory pressure / idle).
   * The shared environment is kept (process-lifetime singleton).
   * Never throws.
   */
  fun releaseAll() {
    lock.withLock {
      try {
        sessions.values.forEach { closeQuietly(it) }
        sessions.clear()
      } catch (_: Throwable) {
      }
    }
  }

  /** Cached session count (memory accounting / tests). Never throws. */
  internal fun cachedCount(): Int {
    return try {
      lock.withLock { sessions.size }
    } catch (_: Throwable) {
      0
    }
  }

  // ---- internals (only reached when ORT is present) ----

  private data class LiveSession(val session: ai.onnxruntime.OrtSession, val key: CacheKey)

  /**
   * T48 S4: shared lazy session load for [infer] and
   * [inferWithFirstOutput]. The caller holds [lock]. Drops stale
   * entries (R3-002), verifies the sha256 on first load, and caches
   * by the full key. Never throws.
   */
  private fun loadSessionLocked(
    modelId: String,
    modelFile: File,
    expectedSha256: String,
    canonical: String
  ): Outcome<LiveSession> {
    return try {
      // R3-002: drop every cached session whose backing file is gone
      // (an update swap deleted the legacy dir). They can never serve
      // again, and this also covers the unreadable-file return below,
      // which must not leak a stale entry.
      sessions.entries.filter { !File(it.key.path).isFile }.forEach { (k, s) ->
        closeQuietly(s)
        sessions.remove(k)
      }
      if (!modelFile.isFile || !modelFile.canRead()) {
        return Outcome.Err(Failure.InvalidInput("model file is not readable: $modelFile"))
      }
      val key = CacheKey(
        modelId, canonical, expectedSha256.trim().lowercase(),
        modelFile.length(), modelFile.lastModified()
      )
      var session = sessions[key]
      // R3-002: the weights may have been swapped since the session
      // was cached: reuse it only while the backing file is still
      // there with the size and mtime the key records. Anything else
      // drops the entry so the load below re-hashes and re-opens.
      if (session != null) {
        val backing = File(canonical)
        if (!backing.isFile || backing.length() != key.length || backing.lastModified() != key.lastModified) {
          closeQuietly(session)
          sessions.remove(key)
          session = null
        }
      }
      if (session == null) {
        // Hash once per load, not per inference: a cached session was
        // verified when it was opened and the file has not changed since.
        val actualSha = sha256Hex(modelFile)
          ?: return Outcome.Err(Failure.InvalidInput("cannot hash model file: $canonical"))
        if (!actualSha.equals(key.sha256, ignoreCase = true)) {
          return Outcome.Err(
            Failure.Integrity("sha256 mismatch for $modelId: expected ${key.sha256}, got $actualSha")
          )
        }
        // Same id, different file/sha: the weights changed, drop it.
        sessions.entries.filter { it.key.modelId == modelId }.forEach { (k, s) ->
          closeQuietly(s)
          sessions.remove(k)
        }
        session = openSession(canonical, modelId)
          ?: return Outcome.Err(Failure.Load("could not create session for $modelId"))
        sessions[key] = session
      }
      Outcome.Ok(LiveSession(session, key))
    } catch (t: Throwable) {
      Outcome.Err(Failure.Inference("inference failed for $modelId: ${t.message}", t.javaClass.name))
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
        // D1: CPU only (NNAPI is deprecated and ~12x slower on Pixel 7a).
        // T47 S4 + transcripcion S4: OCR and diarization sessions scale to
        // more threads; the rest stay at 2.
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
    inputs: List<TensorInput>,
    outputNames: List<String>
  ): Outcome<List<TensorOutput>> {
    val tensors = mutableListOf<ai.onnxruntime.OnnxTensor>()
    try {
      val env = environment()
      val feed = LinkedHashMap<String, ai.onnxruntime.OnnxTensor>()
      for (input in inputs) {
        val expected = input.shape.fold(1L) { acc, d -> acc * d }
        if (expected != input.data.size.toLong()) {
          return Outcome.Err(
            Failure.InvalidInput(
              "tensor ${input.name}: shape ${input.shape.toList()} needs $expected floats, got ${input.data.size}"
            )
          )
        }
        val tensor = ai.onnxruntime.OnnxTensor.createTensor(
          env, FloatBuffer.wrap(input.data), input.shape
        )
        tensors.add(tensor)
        feed[input.name] = tensor
      }
      session.run(feed).use { result ->
        val out = outputNames.map { name ->
          val node = try {
            result.get(name).orElse(null)
          } catch (t: Throwable) {
            return Outcome.Err(Failure.Inference("missing output $name for ${key.modelId}: ${t.message}"))
          }
          val tensor = node as? ai.onnxruntime.OnnxTensor
            ?: return Outcome.Err(Failure.Inference("output $name for ${key.modelId} is not a tensor"))
          val value = try {
            tensor.value
          } catch (t: Throwable) {
            return Outcome.Err(Failure.Inference("cannot read output $name for ${key.modelId}: ${t.message}"))
          }
          // T47 S4: copy the output straight into one FloatArray.
          // Boxing every float into a MutableList<Float> first triples
          // the transient garbage: a batched rec output holds tens of
          // millions of floats (e.g. 8 lines x 248 steps x 18710
          // classes ~= 37M ~= 142MB on the parity pages, up to ~293MB
          // at REC_MAX_W), which OOMs the process as boxed Floats.
          // Same floats in the same row-major order, no boxes.
          val total = countFloats(value)
            ?: return Outcome.Err(Failure.Inference("output $name for ${key.modelId} is not float32"))
          val flat = FloatArray(total)
          if (fillFloats(value, flat, 0) != total) {
            return Outcome.Err(Failure.Inference("output $name for ${key.modelId} is not float32"))
          }
          TensorOutput(flat, shapeOf(value))
        }
        return Outcome.Ok(out)
      }
    } catch (t: Throwable) {
      // A failed session may be poisoned: drop it so the next call reloads.
      try {
        closeQuietly(session)
        sessions.remove(key)
      } catch (_: Throwable) {
      }
      if (t is ai.onnxruntime.OrtException) {
        return Outcome.Err(Failure.Inference("inference failed for ${key.modelId}: ${t.message}", "OrtException"))
      }
      return Outcome.Err(Failure.Inference("inference failed for ${key.modelId}: ${t.message}", t.javaClass.name))
    } finally {
      tensors.forEach { closeQuietly(it) }
    }
  }

  /**
   * T48 S4: runSession twin for [inferWithFirstOutput]: the output
   * tensor is never materialized (`tensor.value` would build nested
   * Java arrays of the whole `[N,T,18710]` rec batch). The [consume]
   * callback reads the native float buffer in place while the result
   * scope keeps the tensor alive; everything closes on the way out.
   * A throwing [consume] is the consumer's failure, not a poisoned
   * session, so it returns without dropping the cached session.
   * Never throws.
   */
  private fun <T> runSessionFirstOutput(
    session: ai.onnxruntime.OrtSession,
    key: CacheKey,
    inputs: List<TensorInput>,
    outputName: String,
    consume: (buffer: FloatBuffer, shape: LongArray) -> T
  ): Outcome<T> {
    val tensors = mutableListOf<ai.onnxruntime.OnnxTensor>()
    try {
      val env = environment()
      val feed = LinkedHashMap<String, ai.onnxruntime.OnnxTensor>()
      for (input in inputs) {
        val expected = input.shape.fold(1L) { acc, d -> acc * d }
        if (expected != input.data.size.toLong()) {
          return Outcome.Err(
            Failure.InvalidInput(
              "tensor ${input.name}: shape ${input.shape.toList()} needs $expected floats, got ${input.data.size}"
            )
          )
        }
        val tensor = ai.onnxruntime.OnnxTensor.createTensor(
          env, FloatBuffer.wrap(input.data), input.shape
        )
        tensors.add(tensor)
        feed[input.name] = tensor
      }
      session.run(feed).use { result ->
        val node = try {
          result.get(outputName).orElse(null)
        } catch (t: Throwable) {
          return Outcome.Err(Failure.Inference("missing output $outputName for ${key.modelId}: ${t.message}"))
        } ?: return Outcome.Err(Failure.Inference("missing output $outputName for ${key.modelId}"))
        val tensor = node as? ai.onnxruntime.OnnxTensor
          ?: return Outcome.Err(Failure.Inference("output $outputName for ${key.modelId} is not a tensor"))
        val shape = try {
          tensor.info.shape
        } catch (t: Throwable) {
          return Outcome.Err(Failure.Inference("cannot read shape of $outputName for ${key.modelId}: ${t.message}"))
        }
        val buffer = try {
          tensor.floatBuffer
        } catch (t: Throwable) {
          return Outcome.Err(Failure.Inference("cannot read output $outputName for ${key.modelId}: ${t.message}"))
        }
        val produced = try {
          consume(buffer, shape)
        } catch (t: Throwable) {
          return Outcome.Err(
            Failure.Inference(
              "output consumer failed for ${key.modelId}: ${t.message}",
              t.javaClass.name
            )
          )
        }
        return Outcome.Ok(produced)
      }
    } catch (t: Throwable) {
      // A failed session may be poisoned: drop it so the next call reloads.
      try {
        closeQuietly(session)
        sessions.remove(key)
      } catch (_: Throwable) {
      }
      if (t is ai.onnxruntime.OrtException) {
        return Outcome.Err(Failure.Inference("inference failed for ${key.modelId}: ${t.message}", "OrtException"))
      }
      return Outcome.Err(Failure.Inference("inference failed for ${key.modelId}: ${t.message}", t.javaClass.name))
    } finally {
      tensors.forEach { closeQuietly(it) }
    }
  }

  /**
   * T47 S4: float32 leaf count of an ORT output value (`null`/other
   * types yield null). Traversal order matches [fillFloats], so the
   * flat copy keeps the old row-major layout exactly.
   */
  private fun countFloats(value: Any?): Int? {
    return when (value) {
      null -> null
      is FloatArray -> value.size
      is Array<*> -> {
        var total = 0
        for (e in value) total += countFloats(e) ?: return null
        total
      }
      else -> null
    }
  }

  /**
   * T47 S4: row-major copy of an ORT output value into [out] from
   * [offset]; returns the next write offset, or -1 on a non-float32
   * leaf. No boxing (see the call site).
   */
  private fun fillFloats(value: Any?, out: FloatArray, offset: Int): Int {
    return when (value) {
      is FloatArray -> {
        value.copyInto(out, offset)
        offset + value.size
      }
      is Array<*> -> {
        var pos = offset
        for (e in value) {
          pos = fillFloats(e, out, pos)
          if (pos < 0) return -1
        }
        pos
      }
      else -> -1
    }
  }

  private fun shapeOf(value: Any?): LongArray {
    val dims = mutableListOf<Long>()
    var cur = value
    while (cur is Array<*> && cur.isNotEmpty()) {
      dims.add(cur.size.toLong())
      cur = cur[0]
    }
    if (cur is FloatArray) dims.add(cur.size.toLong())
    return dims.toLongArray()
  }

  private fun sha256Hex(file: File): String? {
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

  private fun closeQuietly(c: AutoCloseable) {
    try {
      c.close()
    } catch (_: Throwable) {
    }
  }
}
