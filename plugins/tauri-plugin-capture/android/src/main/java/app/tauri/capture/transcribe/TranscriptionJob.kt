package app.tauri.capture.transcribe

import app.tauri.capture.audio.DecodeCancelledException
import app.tauri.capture.ml.diar.PcmSource
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * T5 S4/S5/S6: pure transcription orchestration (JVM-testable, no
 * Android/ORT imports): interview audio (AAC) → 16 kHz float PCM
 * chunks written to an app-cache temp file (which also backs the
 * [PcmSource] for diarization) and streamed into VAD → speech
 * segments capped at [MAX_SEGMENT_S] per Moonshine call → text with
 * absolute start/end ms. Empty/whitespace ASR results are dropped.
 *
 * Speaker rule (documented here): with diarization each ASR segment
 * takes the diar turn with the largest time overlap
 * (`min(end)-max(start)`, ties toward the smaller diar speaker id);
 * labels are "1","2",… in order of first appearance across the
 * segments. A segment with no overlapping turn (or an empty diar
 * result) falls back to "1" so the store's `diarized` validation
 * (every segment needs a speaker) always holds.
 *
 * Progress is weighted: decode+VAD+ASR fills the main span (0–100
 * without diarization, 0–70 with it) and diarization fills 70–100,
 * reported 0–100 with a phase name; cancellation is checked between
 * chunks/segments (and inside the injected runners). Errors map to
 * the stable [TranscriptionErrors] codes. The temp file is deleted
 * at the end, including cancel/error paths.
 */
object TranscriptionErrors {
  const val MODELS_MISSING = "models_missing"
  const val AUDIO_UNREADABLE = "audio_unreadable"
  const val CANCELLED = "cancelled"
  const val TIME_LIMIT = "time_limit"
  const val OUT_OF_MEMORY = "out_of_memory"
  const val INTERNAL = "internal"
  const val BUSY = "busy"
}

object TranscriptionPhases {
  const val DECODING = "decoding"
  const val TRANSCRIBING = "transcribing"
  const val DIARIZING = "diarizing"
}

/** One kept transcript segment: absolute ms plus optional speaker label. */
data class TranscriptPiece(
  val startMs: Long,
  val endMs: Long,
  val text: String,
  val speaker: String?
)

/** One model that produced (part of) the transcript (store shape). */
data class UsedModel(val id: String, val version: String, val sha256: String)

/** Full transcription result handed to JS for `store_set_transcript`. */
data class TranscriptionResult(
  val segments: List<TranscriptPiece>,
  val models: List<UsedModel>,
  val diarized: Boolean
)

data class TranscriptionProgress(val percent: Int, val phase: String)

sealed interface TranscriptionOutcome {
  data class Ok(val result: TranscriptionResult) : TranscriptionOutcome
  data class Err(val code: String, val missingModelIds: List<String> = emptyList()) : TranscriptionOutcome
}

/** VAD raw speech span in 16 kHz samples (end exclusive). */
data class RawSpeech(val startSample: Long, val endSample: Long)

/** VAD speech span in seconds after the bench tail (pad/merge/drop). */
data class TimedSpeech(val startS: Double, val endS: Double)

/** One diarization turn in absolute ms attributed to a diar speaker id. */
data class DiarTurn(val startMs: Long, val endMs: Long, val speaker: Int)

sealed interface DiarOutcome {
  data class Ok(val turns: List<DiarTurn>) : DiarOutcome
  data class Err(val reason: String) : DiarOutcome
}

/** Audio decode to 16 kHz mono float chunks (real: [Pcm16kDecoder]). */
interface TranscriptionDecoder {
  @Throws(Exception::class)
  fun decode(
    file: File,
    onChunk: (FloatArray) -> Unit,
    onProgress: (decodedMs: Long, totalMs: Long) -> Unit,
    isCancelled: () -> Boolean
  )
}

/** Streaming VAD over 16 kHz chunks (real: SileroVad + postProcess).
 *
 * R3-002: `accept` returns the raw spans completed during that chunk
 * and `finish` returns only the undelivered tail (raw, not
 * post-processed). The job accumulates both and post-processes the
 * unified history once (see [postProcessVad]) — deriving everything
 * from `finish` alone silently drops all speech before the final
 * flush (flush is tail-only: empty when the file ends in silence).
 */
interface VadSession {
  fun accept(chunk: FloatArray): List<RawSpeech>
  fun finish(): List<RawSpeech>
}

/** One Moonshine run over a <= 30 s 16 kHz slice (real: MoonshineAsr). */
interface AsrRunner {
  fun transcribe(segment16k: FloatArray): String
}

/** Reference to the temp-file PCM for diarization (re-readable). */
interface PcmSourceRef {
  val lengthSamples: Int
  fun read(offsetSamples: Int, count: Int): FloatArray
}

/** Speaker diarization over the temp-file PCM (real: SpeakerDiarizer). */
interface DiarRunner {
  fun diarize(
    source: PcmSourceRef,
    onProgress: (done: Int, total: Int) -> Unit,
    isCancelled: () -> Boolean
  ): DiarOutcome
}

/** Thrown by fakes (and the real decoder) when [isCancelled] fires. */
class TranscriptionCancelledException(message: String = "transcription cancelled") : Exception(message)

/** Moonshine collapses past ~80 s; cap every ASR call well below that. */
const val MAX_SEGMENT_S = 30.0

/** 16 kHz mono float PCM this job streams. */
const val TRANSCRIPTION_SAMPLE_RATE = 16000

/** VAD tail: pad each raw span, merge small gaps, drop crumbs. */
const val VAD_PAD_S = 0.15
const val VAD_MERGE_GAP_S = 0.25
const val VAD_MIN_LEN_S = 0.2

/**
 * The `vad_segment.py` tail over the unified drained raws (accept
 * spans + flush tail): pad 0.15 s (clamped at zero), merge gaps
 * < 0.25 s, drop crumbs < 0.2 s. Pure. Mirrors
 * [app.tauri.capture.ml.asr.SileroVad.postProcess] (same params) so
 * the job stays ORT-free; parity is pinned by the gated real-engines
 * test (WER) and the pure post-process equality test.
 */
fun postProcessVad(
  segments: List<RawSpeech>,
  sampleRate: Int = TRANSCRIPTION_SAMPLE_RATE,
  padS: Double = VAD_PAD_S,
  mergeGapS: Double = VAD_MERGE_GAP_S,
  minLenS: Double = VAD_MIN_LEN_S
): List<TimedSpeech> {
  val padded = segments.map { s ->
    val a = maxOf(0.0, s.startSample.toDouble() / sampleRate - padS)
    val b = s.endSample.toDouble() / sampleRate + padS
    a to b
  }
  val merged = mutableListOf<Pair<Double, Double>>()
  for ((a, b) in padded) {
    val last = merged.lastOrNull()
    if (last != null && a - last.second < mergeGapS) {
      merged[merged.lastIndex] = last.first to maxOf(last.second, b)
    } else {
      merged.add(a to b)
    }
  }
  return merged.filter { (a, b) -> b - a >= minLenS }.map { (a, b) -> TimedSpeech(a, b) }
}

/**
 * Splits `[startS, endS)` into sequential windows of at most
 * [maxLenS] seconds (the tail keeps the remainder). Pure.
 */
fun splitLongSegment(
  startS: Double,
  endS: Double,
  maxLenS: Double = MAX_SEGMENT_S
): List<Pair<Double, Double>> {
  if (!(endS > startS) || maxLenS <= 0.0) return emptyList()
  val out = mutableListOf<Pair<Double, Double>>()
  var s = startS
  while (s < endS) {
    val e = min(s + maxLenS, endS)
    out.add(s to e)
    s = e
  }
  return out
}

/**
 * Assigns each segment the diar speaker with the largest time
 * overlap (ties toward the smaller diar speaker id), labelled
 * "1","2",… by first appearance; empty diar output labels all "1".
 * Pure.
 */
fun assignSpeakers(segments: List<TranscriptPiece>, turns: List<DiarTurn>): List<String> {
  if (segments.isEmpty()) return emptyList()
  if (turns.isEmpty()) return List(segments.size) { "1" }
  val labelBySpeaker = LinkedHashMap<Int, String>()
  var next = 1
  return segments.map { seg ->
    var best = turns[0].speaker
    var bestOverlap = -1L
    for (t in turns) {
      val overlap = max(0L, min(seg.endMs, t.endMs) - max(seg.startMs, t.startMs))
      if (overlap > bestOverlap || (overlap == bestOverlap && t.speaker < best)) {
        bestOverlap = overlap
        best = t.speaker
      }
    }
    labelBySpeaker.getOrPut(best) {
      val label = next.toString()
      next++
      label
    }
  }
}

/**
 * Temp-file PCM (little-endian float32) backing the diarization
 * [PcmSource]: re-readable windows without holding the interview in
 * RAM. Short sources shrink honestly (never longer than requested).
 */
class FileFloatPcmSource(
  private val file: File,
  override val lengthSamples: Int
) : PcmSource {
  override fun read(offsetSamples: Int, count: Int): FloatArray {
    if (offsetSamples < 0 || count <= 0) return FloatArray(0)
    val n = min(count, max(0, lengthSamples - offsetSamples))
    if (n <= 0) return FloatArray(0)
    RandomAccessFile(file, "r").use { raf ->
      raf.seek(offsetSamples.toLong() * 4L)
      val bytes = ByteArray(n * 4)
      var read = 0
      while (read < bytes.size) {
        val r = raf.read(bytes, read, bytes.size - read)
        if (r < 0) break
        read += r
      }
      val floats = read / 4
      val out = FloatArray(floats)
      val buf = ByteBuffer.wrap(bytes, 0, floats * 4).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until floats) out[i] = buf.float
      return out
    }
  }

  fun asRef(): PcmSourceRef = object : PcmSourceRef {
    override val lengthSamples: Int get() = this@FileFloatPcmSource.lengthSamples
    override fun read(offsetSamples: Int, count: Int): FloatArray =
      this@FileFloatPcmSource.read(offsetSamples, count)
  }
}

class TranscriptionJob(
  private val audioFile: File,
  private val cacheDir: File,
  private val diarize: Boolean,
  private val missingModelIds: List<String> = emptyList(),
  private val models: List<UsedModel> = emptyList(),
  private val decoder: TranscriptionDecoder,
  private val vad: VadSession,
  private val asr: AsrRunner,
  private val diarizer: DiarRunner? = null,
  private val sampleRate: Int = TRANSCRIPTION_SAMPLE_RATE,
  private val onProgress: (TranscriptionProgress) -> Unit = {},
  private val isCancelled: () -> Boolean = { false }
) {

  fun run(): TranscriptionOutcome {
    if (missingModelIds.isNotEmpty()) {
      return TranscriptionOutcome.Err(TranscriptionErrors.MODELS_MISSING, missingModelIds.toList())
    }
    // Main span fills 0–100 alone, else 0–70 (diarization takes 70–100).
    val mainEnd = if (diarize) 70 else 100
    val decodeEnd = mainEnd / 2
    var lastPercent = -1
    fun emit(percent: Int, phase: String) {
      val p = percent.coerceIn(0, 100)
      if (p < lastPercent) return
      lastPercent = p
      try {
        onProgress(TranscriptionProgress(p, phase))
      } catch (_: Exception) {
      }
    }
    val tmp = File(cacheDir, "transcription-${UUID.randomUUID()}.pcm32f")
    try {
      emit(0, TranscriptionPhases.DECODING)
      if (isCancelled()) return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      var totalSamples = 0L
      // R3-002: accumulate every raw span completed during decode;
      // flush alone is only the undelivered tail.
      val allRaws = mutableListOf<RawSpeech>()
      try {
        DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
          decoder.decode(
            audioFile,
            onChunk = { chunk ->
              if (isCancelled()) throw TranscriptionCancelledException()
              val buf = ByteBuffer.allocate(chunk.size * 4).order(ByteOrder.LITTLE_ENDIAN)
              for (v in chunk) buf.putFloat(v)
              out.write(buf.array())
              totalSamples += chunk.size
              allRaws += vad.accept(chunk)
            },
            onProgress = { decodedMs, totalMs ->
              if (totalMs > 0) {
                emit(((decodedMs.toDouble() / totalMs.toDouble()) * decodeEnd).toInt(), TranscriptionPhases.DECODING)
              }
            },
            isCancelled = isCancelled
          )
        }
      } catch (_: TranscriptionCancelledException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      } catch (_: DecodeCancelledException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      } catch (_: OutOfMemoryError) {
        return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
      } catch (_: java.io.IOException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.AUDIO_UNREADABLE)
      } catch (_: IllegalArgumentException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.AUDIO_UNREADABLE)
      } catch (_: Exception) {
        return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
      }
      if (isCancelled()) return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      emit(decodeEnd, TranscriptionPhases.DECODING)

      val timed = try {
        allRaws += vad.finish()
        postProcessVad(allRaws, sampleRate)
      } catch (_: OutOfMemoryError) {
        return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
      } catch (_: Exception) {
        return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
      }
      val pieces = timed.flatMap { splitLongSegment(it.startS, it.endS) }
      val source = FileFloatPcmSource(tmp, totalSamples.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).asRef()

      val kept = mutableListOf<TranscriptPiece>()
      val asrSpan = mainEnd - decodeEnd
      for ((index, piece) in pieces.withIndex()) {
        if (isCancelled()) return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
        val fromSample = (piece.first * sampleRate).toLong().coerceAtLeast(0L)
        val toSample = (piece.second * sampleRate).toLong().coerceAtMost(totalSamples)
        val count = (toSample - fromSample).toInt().coerceAtLeast(0)
        val pcm = if (count > 0) {
          try {
            source.read(fromSample.toInt(), count)
          } catch (_: OutOfMemoryError) {
            return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
          } catch (_: Exception) {
            return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
          }
        } else {
          FloatArray(0)
        }
        val text = try {
          if (pcm.isEmpty()) "" else asr.transcribe(pcm)
        } catch (_: OutOfMemoryError) {
          return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
        } catch (_: Exception) {
          return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
        }
        emit(decodeEnd + (((index + 1).toDouble() / pieces.size.toDouble()) * asrSpan).toInt(), TranscriptionPhases.TRANSCRIBING)
        if (text.isBlank()) continue
        kept.add(
          TranscriptPiece(
            startMs = (piece.first * 1000.0).roundToLong(),
            endMs = (piece.second * 1000.0).roundToLong(),
            text = text.trim(),
            speaker = null
          )
        )
      }
      if (isCancelled()) return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      emit(mainEnd, TranscriptionPhases.TRANSCRIBING)

      if (!diarize) {
        emit(100, TranscriptionPhases.TRANSCRIBING)
        return TranscriptionOutcome.Ok(TranscriptionResult(kept, models.toList(), false))
      }
      val runner = diarizer ?: return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
      emit(mainEnd, TranscriptionPhases.DIARIZING)
      val turns = try {
        when (
          val o = runner.diarize(
            source,
            onProgress = { done, total ->
              if (total > 0) {
                emit(mainEnd + ((done.toDouble() / total.toDouble()) * (100 - mainEnd)).toInt(), TranscriptionPhases.DIARIZING)
              }
            },
            isCancelled = isCancelled
          )
        ) {
          is DiarOutcome.Ok -> o.turns
          is DiarOutcome.Err ->
            if (o.reason == TranscriptionErrors.CANCELLED || isCancelled()) {
              return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
            } else {
              return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
            }
        }
      } catch (_: TranscriptionCancelledException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      } catch (_: DecodeCancelledException) {
        return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      } catch (_: OutOfMemoryError) {
        return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
      } catch (_: Exception) {
        return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
      }
      if (isCancelled()) return TranscriptionOutcome.Err(TranscriptionErrors.CANCELLED)
      val labels = assignSpeakers(kept, turns)
      val labeled = kept.mapIndexed { i, seg -> seg.copy(speaker = labels.getOrElse(i) { "1" }) }
      emit(100, TranscriptionPhases.DIARIZING)
      return TranscriptionOutcome.Ok(TranscriptionResult(labeled, models.toList(), true))
    } catch (_: OutOfMemoryError) {
      return TranscriptionOutcome.Err(TranscriptionErrors.OUT_OF_MEMORY)
    } catch (_: Exception) {
      return TranscriptionOutcome.Err(TranscriptionErrors.INTERNAL)
    } finally {
      try {
        if (tmp.exists()) tmp.delete()
      } catch (_: Exception) {
      }
    }
  }
}
