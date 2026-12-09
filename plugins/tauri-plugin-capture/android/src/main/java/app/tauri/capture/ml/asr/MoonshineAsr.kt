package app.tauri.capture.ml.asr

import app.tauri.capture.ml.OnnxEngine
import java.io.File

/**
 * T1 S4/S8: Moonshine streaming tiny-es transcription on the app ORT
 * stack (via [AsrOrt]: the frontend/adapter/decoder graphs need int64
 * inputs, which [OnnxEngine]'s float32-only `TensorInput` cannot
 * model; widening it is outside this task's edit surfaces).
 *
 * Ports `scripts/ml-bench/asr-device/src/moonshine_runner.cpp`
 * exactly (which itself mirrors `scripts/ml-bench/asr/moonshine_onnx.py`):
 * streaming frontend (32000-sample chunks, states carried, whole-clip
 * mode over the zero-padded clip) → sliding-window encoder (H=96 past
 * frames re-fed, LOOK=16 lookahead withheld as unstable, BLOCK=128 new
 * frames per window; whole-utterance fallback when n <= H+LOOK) →
 * adapter (`pos_offset` 0) → cross_kv → decoder_kv greedy loop with KV
 * cache (BOS=1, EOS=2, MAX_TOKENS=448). The five int8 graphs plus the
 * fp32-only frontend are the benched set; ids decode with
 * [MoonshineTokenizer] (the same `tokenizer.json` the desktop bench
 * uses, so parity is same-ids ⇒ same text).
 *
 * Two review findings shape the guards: inputs longer than MAX_POS
 * frames are rejected BEFORE the frontend runs (R3-005 — the encoder
 * has 4096 positions = ~82 s; feeding minutes would silently produce
 * garbage), and the vocabulary size is read from the logits tensor
 * shape at runtime, never hardcoded (R3-006).
 */
class MoonshineAsr private constructor(
  private val modelDir: File,
  private val shas: Map<String, String>,
  private val tokenizer: MoonshineTokenizer
) {

  data class Result(val tokenIds: List<Int>, val text: String, val truncated: Boolean)

  fun transcribe(pcm: FloatArray): OnnxEngine.Outcome<Result> {
    if (pcm.isEmpty()) {
      return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("moonshine: empty input"))
    }
    // R3-005: reject before the frontend runs, not after it.
    val wantFrames = (pcm.size + FRAME_SAMPLES - 1) / FRAME_SAMPLES
    if (wantFrames > MAX_POS) {
      return OnnxEngine.Outcome.Err(
        OnnxEngine.Failure.InvalidInput(
          "moonshine: $wantFrames frames > MAX_POS $MAX_POS (~82 s); endpoint into shorter pieces"
        )
      )
    }
    val feats = when (val r = runFrontend(pcm, wantFrames)) {
      is OnnxEngine.Outcome.Err -> return r
      is OnnxEngine.Outcome.Ok -> r.value
    }
    if (feats.size != wantFrames * FEAT_DIM) {
      return OnnxEngine.Outcome.Err(
        OnnxEngine.Failure.Inference("moonshine: frontend emitted ${feats.size} floats, want ${wantFrames * FEAT_DIM}")
      )
    }
    val encoded = encodeWindowed(feats, wantFrames)
      ?: return OnnxEngine.Outcome.Err(
        OnnxEngine.Failure.Inference("moonshine: encoder failed")
      )
    val memory = when (val r = runAdapter(encoded, wantFrames)) {
      is OnnxEngine.Outcome.Err -> return r
      is OnnxEngine.Outcome.Ok -> r.value
    }
    val (kCross, vCross) = when (val r = runCrossKv(memory, wantFrames)) {
      is OnnxEngine.Outcome.Err -> return r
      is OnnxEngine.Outcome.Ok -> r.value
    }
    val ids = when (val r = runDecoder(kCross, vCross)) {
      is OnnxEngine.Outcome.Err -> return r
      is OnnxEngine.Outcome.Ok -> r.value
    }
    return OnnxEngine.Outcome.Ok(Result(ids.ids, tokenizer.decode(ids.ids), ids.truncated))
  }

  fun close() {
    AsrOrt.release(ENGINE_FRONTEND)
    AsrOrt.release(ENGINE_ENCODER)
    AsrOrt.release(ENGINE_ADAPTER)
    AsrOrt.release(ENGINE_CROSS_KV)
    AsrOrt.release(ENGINE_DECODER)
  }

  // ---- frontend: streaming conv over the padded clip ----

  private fun runFrontend(pcm: FloatArray, wantFrames: Int): OnnxEngine.Outcome<FloatArray> {
    val padded = (pcm.size + CHUNK_SAMPLES - 1) / CHUNK_SAMPLES * CHUNK_SAMPLES
    val audio = FloatArray(padded)
    pcm.copyInto(audio)
    var sampleBuffer = FloatArray(1 * 79)
    var sampleLen = LongArray(1)
    var conv1 = FloatArray(1 * 320 * 4)
    var conv2 = FloatArray(1 * 640 * 4)
    var frameCount = LongArray(1)
    val feats = FloatArray(wantFrames * FEAT_DIM)
    var written = 0
    var off = 0
    while (off < padded) {
      val chunk = audio.copyOfRange(off, off + CHUNK_SAMPLES)
      val inputs = listOf(
        AsrOrt.OrtInput.F32("audio_chunk", chunk, longArrayOf(1L, CHUNK_SAMPLES.toLong())),
        AsrOrt.OrtInput.F32("sample_buffer", sampleBuffer, longArrayOf(1L, 79L)),
        AsrOrt.OrtInput.I64("sample_len", sampleLen, longArrayOf(1L)),
        AsrOrt.OrtInput.F32("conv1_buffer", conv1, longArrayOf(1L, 320L, 4L)),
        AsrOrt.OrtInput.F32("conv2_buffer", conv2, longArrayOf(1L, 640L, 4L)),
        AsrOrt.OrtInput.I64("frame_count", frameCount, longArrayOf(1L))
      )
      val names = listOf(
        "features", "sample_buffer_out", "sample_len_out",
        "conv1_buffer_out", "conv2_buffer_out", "frame_count_out"
      )
      val out = when (val r = fileInfer(ENGINE_FRONTEND, FILE_FRONTEND, inputs, names)) {
        is OnnxEngine.Outcome.Err -> return r
        is OnnxEngine.Outcome.Ok -> r.value
      }
      val f = out[0] as? AsrOrt.OrtValue.F32
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend features not float32"))
      val frames = f.shape.getOrNull(1)?.toInt() ?: 0
      val take = minOf(frames * FEAT_DIM, feats.size - written)
      f.data.copyInto(feats, written, 0, take)
      written += take
      sampleBuffer = (out[1] as? AsrOrt.OrtValue.F32)?.data
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend state not float32"))
      sampleLen = (out[2] as? AsrOrt.OrtValue.I64)?.data
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend sample_len not int64"))
      conv1 = (out[3] as? AsrOrt.OrtValue.F32)?.data
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend conv1 not float32"))
      conv2 = (out[4] as? AsrOrt.OrtValue.F32)?.data
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend conv2 not float32"))
      frameCount = (out[5] as? AsrOrt.OrtValue.I64)?.data
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine frontend frame_count not int64"))
      off += CHUNK_SAMPLES
    }
    return OnnxEngine.Outcome.Ok(feats.copyOf(written))
  }

  // ---- encoder: sliding window (H past, LOOK withheld, BLOCK new) ----

  private fun encodeWhole(feats: FloatArray, frames: Int): FloatArray? {
    val inputs = listOf(
      AsrOrt.OrtInput.F32("features", feats.copyOf(frames * FEAT_DIM), longArrayOf(1L, frames.toLong(), FEAT_DIM.toLong()))
    )
    return when (val r = fileInfer(ENGINE_ENCODER, FILE_ENCODER, inputs, listOf("encoded"))) {
      is OnnxEngine.Outcome.Err -> null
      is OnnxEngine.Outcome.Ok -> (r.value[0] as? AsrOrt.OrtValue.F32)?.data
    }
  }

  private fun encodeWindowed(feats: FloatArray, frames: Int): FloatArray? {
    if (frames <= H + LOOK) {
      return encodeWhole(feats, frames)
    }
    val out = FloatArray(frames * FEAT_DIM)
    var e = 0
    while (e < frames) {
      val target = minOf(frames, e + BLOCK + LOOK)
      val s = maxOf(0, e - H)
      val wlen = target - s
      val win = encodeWhole(feats.copyOfRange(s * FEAT_DIM, target * FEAT_DIM), wlen) ?: return null
      val lo = e - s
      val hi = if (target == frames) wlen else wlen - LOOK
      if (hi <= lo) break
      win.copyInto(out, e * FEAT_DIM, lo * FEAT_DIM, hi * FEAT_DIM)
      e += hi - lo
    }
    return out.copyOf(e * FEAT_DIM)
  }

  // ---- adapter + cross_kv ----

  private fun runAdapter(encoded: FloatArray, frames: Int): OnnxEngine.Outcome<FloatArray> {
    val inputs = listOf(
      AsrOrt.OrtInput.F32("encoded", encoded, longArrayOf(1L, frames.toLong(), FEAT_DIM.toLong())),
      AsrOrt.OrtInput.I64("pos_offset", longArrayOf(0L), longArrayOf(1L))
    )
    return when (val r = fileInfer(ENGINE_ADAPTER, FILE_ADAPTER, inputs, listOf("memory"))) {
      is OnnxEngine.Outcome.Err -> r
      is OnnxEngine.Outcome.Ok ->
        (r.value[0] as? AsrOrt.OrtValue.F32)?.let { OnnxEngine.Outcome.Ok(it.data) }
          ?: OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine adapter memory not float32"))
    }
  }

  private data class CrossKv(val k: AsrOrt.OrtValue.F32, val v: AsrOrt.OrtValue.F32)

  private fun runCrossKv(memory: FloatArray, frames: Int): OnnxEngine.Outcome<CrossKv> {
    val inputs = listOf(
      AsrOrt.OrtInput.F32("memory", memory, longArrayOf(1L, frames.toLong(), FEAT_DIM.toLong()))
    )
    return when (val r = fileInfer(ENGINE_CROSS_KV, FILE_CROSS_KV, inputs, listOf("k_cross", "v_cross"))) {
      is OnnxEngine.Outcome.Err -> r
      is OnnxEngine.Outcome.Ok -> {
        val k = r.value[0] as? AsrOrt.OrtValue.F32
        val v = r.value[1] as? AsrOrt.OrtValue.F32
        if (k == null || v == null) {
          OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine cross_kv outputs not float32"))
        } else {
          OnnxEngine.Outcome.Ok(CrossKv(k, v))
        }
      }
    }
  }

  // ---- decoder: greedy loop with KV cache ----

  private data class Decoded(val ids: List<Int>, val truncated: Boolean)

  private fun runDecoder(kCross: AsrOrt.OrtValue.F32, vCross: AsrOrt.OrtValue.F32): OnnxEngine.Outcome<Decoded> {
    var kSelf = AsrOrt.OrtValue.F32(FloatArray(0), longArrayOf(6L, 1L, 8L, 0L, 40L))
    var vSelf = AsrOrt.OrtValue.F32(FloatArray(0), longArrayOf(6L, 1L, 8L, 0L, 40L))
    var token = BOS.toLong()
    val ids = mutableListOf<Int>()
    var truncated = false
    for (step in 0 until MAX_TOKENS) {
      val inputs = listOf(
        AsrOrt.OrtInput.I64("token", longArrayOf(token), longArrayOf(1L, 1L)),
        AsrOrt.OrtInput.F32("k_self", kSelf.data, kSelf.shape),
        AsrOrt.OrtInput.F32("v_self", vSelf.data, vSelf.shape),
        AsrOrt.OrtInput.F32("out_k_cross", kCross.data, kCross.shape),
        AsrOrt.OrtInput.F32("out_v_cross", vCross.data, vCross.shape)
      )
      val names = listOf("logits", "out_k_self", "out_v_self", "out_k_cross", "out_v_cross")
      val out = when (val r = fileInfer(ENGINE_DECODER, FILE_DECODER, inputs, names)) {
        is OnnxEngine.Outcome.Err -> return r
        is OnnxEngine.Outcome.Ok -> r.value
      }
      val logits = out[0] as? AsrOrt.OrtValue.F32
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine logits not float32"))
      // R3-006: vocabulary size from the logits shape, never assumed.
      val vocab = logits.shape.getOrNull(2)?.toInt()
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine logits rank != 3"))
      if (logits.data.size < vocab) {
        return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine logits smaller than vocab $vocab"))
      }
      var best = 0
      var bestVal = logits.data[0]
      for (i in 1 until vocab) {
        val v = logits.data[i]
        if (v > bestVal) {
          bestVal = v
          best = i
        }
      }
      kSelf = out[1] as? AsrOrt.OrtValue.F32
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine k_self not float32"))
      vSelf = out[2] as? AsrOrt.OrtValue.F32
        ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.Inference("moonshine v_self not float32"))
      token = best.toLong()
      if (best == EOS) break
      ids.add(best)
      if (step == MAX_TOKENS - 1) truncated = true
    }
    return OnnxEngine.Outcome.Ok(Decoded(ids, truncated))
  }

  private fun fileInfer(
    engineId: String,
    fileName: String,
    inputs: List<AsrOrt.OrtInput>,
    outputs: List<String>
  ): OnnxEngine.Outcome<List<AsrOrt.OrtValue>> {
    val sha = shas[fileName]
      ?: return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("moonshine: no sha for $fileName"))
    return AsrOrt.infer(engineId, File(modelDir, fileName), sha, inputs, outputs)
  }

  companion object {
    const val MODEL_ID = "asr-moonshine-tiny-es"
    const val FILE_FRONTEND = "frontend.onnx"
    const val FILE_ENCODER = "encoder_int8.onnx"
    const val FILE_ADAPTER = "adapter_int8.onnx"
    const val FILE_CROSS_KV = "cross_kv_int8.onnx"
    const val FILE_DECODER = "decoder_kv_int8.onnx"
    const val FILE_TOKENIZER = "tokenizer.json"

    const val SAMPLE_RATE = 16000
    const val FRAME_SAMPLES = 320
    const val CHUNK_SAMPLES = 32000
    const val FEAT_DIM = 320
    const val MAX_POS = 4096
    const val MAX_TOKENS = 448
    const val BOS = 1
    const val EOS = 2
    const val H = 96
    const val LOOK = 16
    const val BLOCK = 128

    const val ENGINE_FRONTEND = "asr-moonshine-frontend"
    const val ENGINE_ENCODER = "asr-moonshine-encoder"
    const val ENGINE_ADAPTER = "asr-moonshine-adapter"
    const val ENGINE_CROSS_KV = "asr-moonshine-cross-kv"
    const val ENGINE_DECODER = "asr-moonshine-decoder"

    fun load(
      modelDir: File,
      shas: Map<String, String>,
      tokenizer: MoonshineTokenizer
    ): OnnxEngine.Outcome<MoonshineAsr> {
      for (name in listOf(FILE_FRONTEND, FILE_ENCODER, FILE_ADAPTER, FILE_CROSS_KV, FILE_DECODER)) {
        val f = File(modelDir, name)
        if (!f.isFile || !f.canRead() || f.length() <= 0) {
          return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("moonshine: missing model file $name"))
        }
        if (shas[name].isNullOrBlank()) {
          return OnnxEngine.Outcome.Err(OnnxEngine.Failure.InvalidInput("moonshine: no sha for $name"))
        }
      }
      return OnnxEngine.Outcome.Ok(MoonshineAsr(modelDir, shas, tokenizer))
    }
  }
}
