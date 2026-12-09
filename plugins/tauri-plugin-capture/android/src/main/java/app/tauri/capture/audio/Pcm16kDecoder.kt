package app.tauri.capture.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import app.tauri.capture.AdtsRecovery
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteOrder

/**
 * T2 S4/S8: thin on-device glue — interview .aac (AAC-LC ADTS 48 kHz mono)
 * → 16 kHz mono float PCM in bounded [Pcm16kChunker.CHUNK_OUTPUT_FRAMES]
 * chunks via [onChunk], never holding the file in RAM.
 *
 * - Total duration comes from [AdtsRecovery.scanFile] frame count
 *   (frames*1024*1000/rate); the extractor is limited to the scanned
 *   [validBytes] so a truncated last frame is never fed to the codec.
 * - Feeds ADTS input to MediaCodec, drains PCM 16-bit output, downmixes to
 *   mono when needed, then streams through [Pcm16kResampler.Streaming48kTo16k].
 * - Handles input/output EOS, codec errors (wrapped with context), and
 *   output-format changes; checks [isCancelled] between emitted chunks and
 *   throws [DecodeCancelledException].
 * - Non-48 kHz streams are rejected by [Pcm16kResampler.resampleTo16kMono]
 *   with a clear error instead of silently degrading transcription input.
 *
 * Not covered by JVM unit tests (android.media stubs cannot decode); T5
 * wires progress/cancellation end-to-end and E2E `interview` exercises real
 * interview files on the emulator.
 */
class Pcm16kDecoder {

  data class Progress(val decodedMs: Long, val totalMs: Long)

  /**
   * Decodes [file] to 16 kHz mono float. Returns the total 16 kHz frames
   * emitted. Calls [onChunk] per bounded block and [onProgress] as input
   * presentation timestamps advance.
   */
  fun decode(
    file: File,
    onChunk: (FloatArray) -> Unit,
    onProgress: (Progress) -> Unit = {},
    isCancelled: () -> Boolean = { false },
    chunkOutputFrames: Int = Pcm16kChunker.CHUNK_OUTPUT_FRAMES
  ): Long {
    val scan = AdtsRecovery.scanFile(file)
    if (scan.frames <= 0) {
      throw IllegalArgumentException(
        "No valid ADTS frames in ${file.name}: discarded ${scan.discardedBytes} bytes"
      )
    }
    val totalMs = Pcm16kProgress.totalMs(scan.frames.toLong(), scan.sampleRate)
    val validBytes = scan.validBytes
    var extractor: MediaExtractor? = null
    var codec: MediaCodec? = null
    // File descriptor kept open while the extractor reads a bounded range.
    var fdHolder: FileInputStream? = null
    try {
      extractor = MediaExtractor()
      if (validBytes > 0 && validBytes < file.length()) {
        fdHolder = FileInputStream(file)
        extractor.setDataSource(fdHolder!!.fd, 0, validBytes)
      } else {
        extractor.setDataSource(file.absolutePath)
      }
      var trackIndex = -1
      var mime: String? = null
      for (i in 0 until extractor.trackCount) {
        val format = extractor.getTrackFormat(i)
        val type = format.getString(MediaFormat.KEY_MIME) ?: continue
        if (type.startsWith("audio/")) {
          trackIndex = i
          mime = type
          break
        }
      }
      if (trackIndex < 0 || mime == null) {
        throw IOException("No audio track found in ${file.name}")
      }
      extractor.selectTrack(trackIndex)

      codec = MediaCodec.createDecoderByType(mime)
      codec.configure(extractor.getTrackFormat(trackIndex), null, null, 0)
      codec.start()

      val stream = Pcm16kResampler.Streaming48kTo16k()
      val pending16k = ArrayDeque<Float>()
      var emitted16k = 0L
      var inputEos = false
      var outputEos = false
      val bufferInfo = MediaCodec.BufferInfo()
      var outSampleRate = scan.sampleRate
      var outChannels = scan.channels

      fun emitReady() {
        while (pending16k.size >= chunkOutputFrames) {
          if (isCancelled()) throw DecodeCancelledException()
          val block = FloatArray(chunkOutputFrames) { pending16k.removeFirst() }
          onChunk(block)
          emitted16k += block.size
        }
      }

      while (!outputEos) {
        if (!inputEos) {
          val inIndex = codec.dequeueInputBuffer(10_000)
          if (inIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inIndex)!!
            val read = extractor.readSampleData(inputBuffer, 0)
            if (read < 0) {
              codec.queueInputBuffer(
                inIndex, 0, 0, 0,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM
              )
              inputEos = true
            } else {
              codec.queueInputBuffer(inIndex, 0, read, extractor.sampleTime, 0)
              extractor.advance()
            }
          }
        }
        val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
        when {
          outIndex >= 0 -> {
            val outputBuffer = codec.getOutputBuffer(outIndex)!!
            if (bufferInfo.size > 0) {
              val dup = outputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
              dup.position(bufferInfo.offset)
              dup.limit(bufferInfo.offset + bufferInfo.size)
              // AAC decoders emit 16-bit little-endian PCM.
              val frames = bufferInfo.size / (2 * outChannels.coerceAtLeast(1))
              val interleaved = FloatArray(frames * outChannels.coerceAtLeast(1))
              for (i in interleaved.indices) {
                interleaved[i] = dup.short / 32768.0f
              }
              val mono48k = Pcm16kResampler.downmixToMono(interleaved, outChannels.coerceAtLeast(1))
              // Fail fast on unexpected rates with the documented clear error.
              val resampled = if (outSampleRate == Pcm16kResampler.SOURCE_SAMPLE_RATE_HZ) {
                stream.process(mono48k)
              } else {
                Pcm16kResampler.resampleTo16kMono(interleaved, outSampleRate, outChannels.coerceAtLeast(1))
              }
              for (v in resampled) pending16k.add(v)
              emitReady()
              val ptsMs = (bufferInfo.presentationTimeUs / 1000).coerceAtLeast(0)
              onProgress(Progress(decodedMs = minOf(ptsMs, totalMs), totalMs = totalMs))
            }
            codec.releaseOutputBuffer(outIndex, false)
            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
              outputEos = true
            }
          }
          outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            val format = codec.outputFormat
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
              outSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
              outChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            }
          }
          outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
            if (inputEos) {
              // No progress possible; keep draining until EOS arrives.
            }
          }
        }
      }
      // Drain streaming leftovers (carry < 3 samples is discarded by design).
      val tail = stream.flush()
      for (v in tail) pending16k.add(v)
      // Emit the final partial block, if any, after one last cancel check.
      while (pending16k.isNotEmpty()) {
        if (isCancelled()) throw DecodeCancelledException()
        val n = minOf(chunkOutputFrames, pending16k.size)
        val block = FloatArray(n) { pending16k.removeFirst() }
        onChunk(block)
        emitted16k += block.size
      }
      onProgress(Progress(decodedMs = totalMs, totalMs = totalMs))
      return emitted16k
    } catch (e: DecodeCancelledException) {
      throw e
    } catch (e: IllegalArgumentException) {
      throw e
    } catch (e: Exception) {
      throw IOException("Failed decompressing ${file.name}: ${e.message}", e)
    } finally {
      try {
        codec?.stop()
      } catch (_: Exception) {
      }
      try {
        codec?.release()
      } catch (_: Exception) {
      }
      try {
        extractor?.release()
      } catch (_: Exception) {
      }
      try {
        fdHolder?.close()
      } catch (_: Exception) {
      }
    }
  }
}
