package app.tauri.capture.transcribe

import app.tauri.capture.audio.Pcm16kDecoder
import app.tauri.capture.ml.ModelSpec
import app.tauri.capture.ml.ModelStore
import app.tauri.capture.ml.OnnxEngine
import app.tauri.capture.ml.asr.MoonshineAsr
import app.tauri.capture.ml.asr.MoonshineTokenizer
import app.tauri.capture.ml.asr.SileroVad
import app.tauri.capture.ml.diar.SpeakerDiarizer
import java.io.File
import java.io.IOException

/**
 * T5 S4: real Android adapters from [TranscriptionJob]'s pure seams to
 * the on-device engines (T1 VAD/ASR, T2 decoder, T3 diarizer). Never
 * throws past the call site except cancellation: engine [Outcome.Err]
 * maps to [IOException] (the job maps those to `internal`), the VAD
 * `sr`/Moonshine int64 graphs run through [AsrOrt] like the bench.
 */
class AndroidTranscriptionDecoder : TranscriptionDecoder {
  override fun decode(
    file: File,
    onChunk: (FloatArray) -> Unit,
    onProgress: (decodedMs: Long, totalMs: Long) -> Unit,
    isCancelled: () -> Boolean
  ) {
    Pcm16kDecoder().decode(
      file,
      onChunk = onChunk,
      onProgress = { p -> onProgress(p.decodedMs, p.totalMs) },
      isCancelled = isCancelled
    )
  }
}

class SileroVadSession(private val vad: SileroVad) : VadSession {
  override fun accept(chunk: FloatArray): List<RawSpeech> {
    return when (val o = vad.accept(chunk)) {
      is OnnxEngine.Outcome.Ok -> o.value.map { RawSpeech(it.startSample, it.endSample) }
      is OnnxEngine.Outcome.Err -> throw IOException("vad accept failed: ${o.failure.reason}")
    }
  }

  /**
   * R3-002: flush is tail-only (the undelivered open segment, empty
   * when the stream ends in silence). The job accumulates every
   * [accept] span and post-processes the unified history once, so
   * this must stay raw — post-processing the tail alone here would
   * reintroduce the boundary merge/pad split.
   */
  override fun finish(): List<RawSpeech> {
    return vad.flush().map { RawSpeech(it.startSample, it.endSample) }
  }
}

class MoonshineAsrRunner(private val asr: MoonshineAsr) : AsrRunner {
  override fun transcribe(segment16k: FloatArray): String {
    if (segment16k.isEmpty()) return ""
    return when (val o = asr.transcribe(segment16k)) {
      is OnnxEngine.Outcome.Ok -> o.value.text
      is OnnxEngine.Outcome.Err -> throw IOException("asr failed: ${o.failure.reason}")
    }
  }
}

class SpeakerDiarizerRunner(
  private val segModel: File,
  private val segSha256: String,
  private val embModel: File,
  private val embSha256: String
) : DiarRunner {
  override fun diarize(
    source: PcmSourceRef,
    onProgress: (done: Int, total: Int) -> Unit,
    isCancelled: () -> Boolean
  ): DiarOutcome {
    val backing = object : app.tauri.capture.ml.diar.PcmSource {
      override val lengthSamples: Int get() = source.lengthSamples
      override fun read(offsetSamples: Int, count: Int): FloatArray =
        source.read(offsetSamples, count)
    }
    return when (
      val o = SpeakerDiarizer.diarize(
        segModel = segModel,
        segSha256 = segSha256,
        embModel = embModel,
        embSha256 = embSha256,
        source = backing,
        onProgress = { _, done, total -> onProgress(done, total) },
        isCancelled = isCancelled
      )
    ) {
      is SpeakerDiarizer.Outcome.Ok ->
        DiarOutcome.Ok(o.value.map { DiarTurn(it.startMs, it.endMs, it.speaker) })
      is SpeakerDiarizer.Outcome.Err -> DiarOutcome.Err(o.reason)
    }
  }
}

/**
 * T5 S5: provenance for one used model in the shape the store accepts
 * (multi-file models join file shas with "+" in catalog file order,
 * like `recognized_text`); null unless every file verifies on disk.
 */
fun usedModelOf(spec: ModelSpec, store: ModelStore): UsedModel? {
  val shas = spec.files.map { file ->
    val onDisk = try {
      store.activeFile(spec.id, file.name)
    } catch (_: Exception) {
      null
    } ?: return null
    if (!onDisk.isFile) return null
    file.sha256
  }
  if (shas.isEmpty()) return null
  return UsedModel(spec.id, spec.version, shas.joinToString("+"))
}

/**
 * T5 S5: ids backing transcription (always ASR + VAD, plus the two
 * diarization nets only when separating speakers).
 */
fun transcriptionModelIds(diarize: Boolean): List<String> =
  if (diarize) {
    listOf("asr-moonshine-tiny-es", "vad-silero-v5", "diar-pyannote-seg-3", "diar-wespeaker-resnet34")
  } else {
    listOf("asr-moonshine-tiny-es", "vad-silero-v5")
  }

/**
 * T5 S4/S5: loads every engine for one job from the installed models
 * (null when a file is missing — the controller reports
 * `models_missing` before starting). The Moonshine graphs share one
 * version dir; the tokenizer loads from the same dir.
 */
class TranscriptionEngines private constructor(
  val vad: SileroVad,
  val asr: MoonshineAsr,
  val segModel: File?,
  val segSha256: String?,
  val embModel: File?,
  val embSha256: String?
) {
  fun close() {
    try {
      vad.close()
    } catch (_: Exception) {
    }
    try {
      asr.close()
    } catch (_: Exception) {
    }
  }

  companion object {
    fun load(store: ModelStore, diarize: Boolean): TranscriptionEngines? {
      val vadSpec = try {
        store.activeSpec("vad-silero-v5")
      } catch (_: Exception) {
        null
      } ?: return null
      val vadFile = try {
        store.activeFile(vadSpec.id)
      } catch (_: Exception) {
        null
      } ?: return null
      val vadSha = vadSpec.files.singleOrNull()?.sha256 ?: return null
      val vad = when (val o = SileroVad.load(vadFile, vadSha)) {
        is OnnxEngine.Outcome.Ok -> o.value
        is OnnxEngine.Outcome.Err -> return null
      }
      val asrSpec = try {
        store.activeSpec("asr-moonshine-tiny-es")
      } catch (_: Exception) {
        null
      } ?: run {
        try {
          vad.close()
        } catch (_: Exception) {
        }
        return null
      }
      val asrDir = try {
        store.activeFile(asrSpec.id, MoonshineAsr.FILE_DECODER)?.parentFile
      } catch (_: Exception) {
        null
      } ?: run {
        try {
          vad.close()
        } catch (_: Exception) {
        }
        return null
      }
      var ok = true
      for (name in listOf(
        MoonshineAsr.FILE_FRONTEND, MoonshineAsr.FILE_ENCODER, MoonshineAsr.FILE_ADAPTER,
        MoonshineAsr.FILE_CROSS_KV, MoonshineAsr.FILE_DECODER
      )) {
        if (!File(asrDir, name).isFile) ok = false
      }
      val tokFile = File(asrDir, MoonshineAsr.FILE_TOKENIZER)
      if (!ok || !tokFile.isFile) {
        try {
          vad.close()
        } catch (_: Exception) {
        }
        return null
      }
      val tokenizer = when (val o = MoonshineTokenizer.load(tokFile)) {
        is MoonshineTokenizer.Outcome.Ok -> o.value
        is MoonshineTokenizer.Outcome.Err -> {
          try {
            vad.close()
          } catch (_: Exception) {
          }
          return null
        }
      }
      val shas = asrSpec.files.associate { it.name to it.sha256 }
      val asr = when (val o = MoonshineAsr.load(asrDir, shas, tokenizer)) {
        is OnnxEngine.Outcome.Ok -> o.value
        is OnnxEngine.Outcome.Err -> {
          try {
            vad.close()
          } catch (_: Exception) {
          }
          return null
        }
      }
      if (!diarize) return TranscriptionEngines(vad, asr, null, null, null, null)
      val segSpec = try {
        store.activeSpec("diar-pyannote-seg-3")
      } catch (_: Exception) {
        null
      }
      val embSpec = try {
        store.activeSpec("diar-wespeaker-resnet34")
      } catch (_: Exception) {
        null
      }
      val segFile = segSpec?.let {
        try {
          store.activeFile(it.id)
        } catch (_: Exception) {
          null
        }
      }
      val embFile = embSpec?.let {
        try {
          store.activeFile(it.id)
        } catch (_: Exception) {
          null
        }
      }
      val segSha = segSpec?.files?.singleOrNull()?.sha256
      val embSha = embSpec?.files?.singleOrNull()?.sha256
      if (segSpec == null || embSpec == null || segFile == null || embFile == null ||
        segSha == null || embSha == null
      ) {
        vad.close()
        asr.close()
        return null
      }
      return TranscriptionEngines(vad, asr, segFile, segSha, embFile, embSha)
    }
  }
}
