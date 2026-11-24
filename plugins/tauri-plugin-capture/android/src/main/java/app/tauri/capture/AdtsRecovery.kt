package app.tauri.capture

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Result of scanning an AAC-LC in ADTS file (.aac) frame by frame.
 *
 * @property frames number of complete valid frames found from the start.
 * @property validBytes bytes covered by those frames (the truncation point).
 * @property sampleRate sample rate in Hz of the valid prefix (0 when no frame).
 * @property channels channel count of the valid prefix (0 when no frame).
 * @property durationMs recovered audio duration: frames x 1024 x 1000 / rate.
 * @property discardedBytes bytes after [validBytes] (partial frame or garbage).
 * @property maxLossMs worst-case audio loss of a cut: at most one frame.
 */
internal data class AdtsScan(
  val frames: Int,
  val validBytes: Long,
  val sampleRate: Int,
  val channels: Int,
  val durationMs: Long,
  val discardedBytes: Long,
  val maxLossMs: Long
)

/**
 * Pure ADTS frame scanner: validates each frame header (sync word, layer 00,
 * profile LC, known sampling index, sane frame length) and stops at the end
 * of the last complete valid frame. A partial trailing frame is discarded.
 *
 * Has no Android dependencies on purpose, so the same cases can run as plain
 * JVM unit tests (`scanBytes`) and are mirrored in `scripts/adts-info.py`.
 */
internal object AdtsRecovery {
  const val SAMPLES_PER_FRAME = 1024
  const val DEFAULT_SAMPLE_RATE = 48_000
  val SAMPLE_RATES = intArrayOf(
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
    16000, 12000, 11025, 8000, 7350
  )

  /** Rounded duration of [frames] ADTS frames at [sampleRate]. */
  fun framesDurationMs(frames: Long, sampleRate: Int): Long {
    val rate = if (sampleRate > 0) sampleRate else DEFAULT_SAMPLE_RATE
    return (frames * SAMPLES_PER_FRAME * 1000 + rate / 2) / rate
  }

  /** Worst-case loss of a cut at [sampleRate]: at most one partial frame. */
  fun maxLossMs(sampleRate: Int): Long = framesDurationMs(1, sampleRate)

  /**
   * T12 S5a listing duration for a finished entry: the sidecar duration
   * wins when measured (>0); otherwise the fresh frame scan of the file
   * wins (same frames*1024*1000/sampleRate rule as everywhere). 0 means
   * still unknown: the UI must not adopt (never fabricate 1 ms).
   */
  fun resolveFinishedDurationMs(sidecarDurationMs: Long?, scannedDurationMs: Long): Long {
    if ((sidecarDurationMs ?: 0L) > 0L) return sidecarDurationMs!!
    return if (scannedDurationMs > 0L) scannedDurationMs else 0L
  }

  internal data class FrameHeader(
    val frameLength: Int,
    val sampleRate: Int,
    val channels: Int
  )

  /**
   * Parses the 7-byte ADTS header in [b]. Returns null when it does not open a
   * valid LC frame, or when it disagrees with the expected stream ([rate] and
   * [channels] are 0 for the first frame, i.e. no expectation yet).
   */
  internal fun parseHeader(b: ByteArray, rate: Int, channels: Int): FrameHeader? {
    if (b.size < 7) return null
    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) return null
    if ((b1 and 0x06) != 0) return null // layer must be 00
    val protectionAbsent = b1 and 0x01
    val headerLen = if (protectionAbsent != 0) 7 else 9
    val b2 = b[2].toInt() and 0xFF
    val b3 = b[3].toInt() and 0xFF
    val b4 = b[4].toInt() and 0xFF
    val b5 = b[5].toInt() and 0xFF
    val profile = (b2 shr 6) and 0x03
    if (profile != 1) return null // must be LC
    val rateIndex = (b2 shr 2) and 0x0F
    if (rateIndex >= SAMPLE_RATES.size) return null
    val frameRate = SAMPLE_RATES[rateIndex]
    val channelConfig = ((b2 and 0x01) shl 2) or (b3 shr 6)
    val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or (b5 shr 5)
    if (frameLength < headerLen) return null
    if (rate != 0 && (frameRate != rate || channelConfig != channels)) return null
    return FrameHeader(frameLength, frameRate, channelConfig)
  }

  private fun finish(frames: Int, validBytes: Long, rate: Int, channels: Int, size: Long): AdtsScan {
    val effectiveRate = if (rate > 0) rate else DEFAULT_SAMPLE_RATE
    val duration = if (frames > 0) framesDurationMs(frames.toLong(), effectiveRate) else 0L
    return AdtsScan(
      frames = frames,
      validBytes = validBytes,
      sampleRate = rate,
      channels = channels,
      durationMs = duration,
      discardedBytes = (size - validBytes).coerceAtLeast(0L),
      maxLossMs = maxLossMs(effectiveRate)
    )
  }

  /** Scans an in-memory ADTS blob (unit-test entry point). */
  fun scanBytes(data: ByteArray, size: Int = data.size): AdtsScan {
    var offset = 0
    var frames = 0
    var rate = 0
    var channels = 0
    val header = ByteArray(7)
    while (true) {
      val remaining = size - offset
      if (remaining < 7) break
      data.copyInto(header, 0, offset, offset + 7)
      val parsed = parseHeader(header, rate, channels) ?: break
      if (parsed.frameLength > remaining) break // partial trailing frame
      if (frames == 0) {
        rate = parsed.sampleRate
        channels = parsed.channels
      }
      frames++
      offset += parsed.frameLength
    }
    return finish(frames, offset.toLong(), rate, channels, size.toLong())
  }

  /**
   * Scans [file] streaming only headers (never loads the audio payload), so
   * a 2-hour recording does not cost RAM. Missing files scan as empty.
   */
  fun scanFile(file: File): AdtsScan {
    if (!file.exists()) return finish(0, 0, 0, 0, 0)
    RandomAccessFile(file, "r").use { raf ->
      val length = raf.length()
      var offset = 0L
      var frames = 0
      var rate = 0
      var channels = 0
      val header = ByteArray(7)
      while (true) {
        val remaining = length - offset
        if (remaining < 7) break
        raf.seek(offset)
        var got = 0
        while (got < 7) {
          val n = raf.read(header, got, 7 - got)
          if (n < 0) break
          got += n
        }
        if (got < 7) break
        val parsed = parseHeader(header, rate, channels) ?: break
        if (parsed.frameLength.toLong() > remaining) break // partial frame
        // CRC headers (9 bytes) need their 2 extra bytes present.
        if (parsed.frameLength < 7) break
        if (frames == 0) {
          rate = parsed.sampleRate
          channels = parsed.channels
        }
        frames++
        offset += parsed.frameLength
      }
      return finish(frames, offset, rate, channels, length)
    }
  }

  /**
   * Truncates [file] at the end of the last complete valid frame.
   * Returns the scan; callers decide what an empty result means (usually:
   * delete a 0-byte or frame-less output).
   */
  fun truncateFile(file: File): AdtsScan {
    val scan = scanFile(file)
    if (scan.discardedBytes > 0 && file.exists()) {
      RandomAccessFile(file, "rw").use { it.setLength(scan.validBytes) }
    }
    return scan
  }

  /**
   * Appends the first [validBytes] of [segment] (its complete frames) to
   * [dest]. Byte concatenation of whole ADTS frames stays valid ADTS.
   * Returns the bytes appended.
   */
  fun appendValidFrames(dest: File, segment: File, validBytes: Long): Long {
    if (validBytes <= 0) return 0
    FileInputStream(segment).use { input ->
      FileOutputStream(dest, true).use { output ->
        val buffer = ByteArray(65536)
        var remaining = validBytes
        while (remaining > 0) {
          val want = minOf(buffer.size.toLong(), remaining).toInt()
          val n = input.read(buffer, 0, want)
          if (n < 0) break
          output.write(buffer, 0, n)
          remaining -= n
        }
        return validBytes - remaining
      }
    }
  }
}
