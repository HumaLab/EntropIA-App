package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JVM tests for the pure scanner [AdtsRecovery.scanBytes].
 *
 * Cases mirror `scripts/adts-info.py --self-test` and the recovery rules in
 * `docs/fase-0-resultados.md` / `PLAN.md`: AAC-LC in ADTS, 48 kHz, mono,
 * duration = frames x 1024 x 1000 / rate (rounded), cut at the last complete
 * frame, byte concatenation of whole frames stays valid.
 */
class AdtsRecoveryTest {

  companion object {
    const val RATE_INDEX_48K = 3
    const val RATE_INDEX_441K = 4
    const val PROFILE_LC = 1
    const val PROFILE_MAIN = 0

    /**
     * Builds one synthetic ADTS frame (header + zero payload), mirroring
     * `make_frame` in `scripts/adts-info.py`.
     */
    fun makeFrame(
      rateIndex: Int = RATE_INDEX_48K,
      channels: Int = 1,
      payloadLen: Int = 100,
      protectionAbsent: Boolean = true,
      profile: Int = PROFILE_LC
    ): ByteArray {
      val headerLen = if (protectionAbsent) 7 else 9
      val frameLength = headerLen + payloadLen
      val header = ByteArray(headerLen)
      header[0] = 0xFF.toByte()
      header[1] = (0xF0 or (if (protectionAbsent) 1 else 0)).toByte()
      header[2] = (((profile and 0x03) shl 6) or ((rateIndex and 0x0F) shl 2) or ((channels shr 2) and 0x01)).toByte()
      header[3] = (((channels and 0x03) shl 6) or ((frameLength shr 11) and 0x03)).toByte()
      header[4] = ((frameLength shr 3) and 0xFF).toByte()
      header[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
      header[6] = (0xFC or 0).toByte()
      if (!protectionAbsent) {
        header[7] = 0x00
        header[8] = 0x00
      }
      return header + ByteArray(payloadLen)
    }

  }

  @Test
  fun `valid stream scans frame count with validBytes equal to size`() {
    val blob = (0 until 10).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val scan = AdtsRecovery.scanBytes(blob)
    val frameLen = makeFrame().size
    assertEquals(10, scan.frames)
    assertEquals(blob.size.toLong(), scan.validBytes)
    assertEquals(blob.size.toLong(), (10 * frameLen).toLong())
    assertEquals(48000, scan.sampleRate)
    assertEquals(1, scan.channels)
    assertEquals(0L, scan.discardedBytes)
  }

  @Test
  fun `valid stream duration is frames times 1024 times 1000 over rate rounded`() {
    val blob = (0 until 10).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val scan = AdtsRecovery.scanBytes(blob)
    // (10 * 1024 * 1000 + 24000) / 48000 = 213
    assertEquals(213L, scan.durationMs)
    assertEquals(AdtsRecovery.framesDurationMs(10, 48000), scan.durationMs)
  }

  @Test
  fun `truncated last frame is cut at last complete frame`() {
    val blob = (0 until 4).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() } + makeFrame().copyOf(20)
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(4, scan.frames)
    assertEquals((blob.size - 20).toLong(), scan.validBytes)
    assertEquals(20L, scan.discardedBytes)
  }

  @Test
  fun `garbage tail after valid frames is discarded`() {
    val valid = (0 until 3).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val garbage = "garbage!".toByteArray()
    val blob = valid + byteArrayOf(0x00, 0xFF.toByte()) + garbage
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(3, scan.frames)
    assertEquals(valid.size.toLong(), scan.validBytes)
    assertEquals((blob.size - valid.size).toLong(), scan.discardedBytes)
  }

  @Test
  fun `zero tail after valid frames is discarded`() {
    val valid = (0 until 3).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val blob = valid + ByteArray(16)
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(3, scan.frames)
    assertEquals(valid.size.toLong(), scan.validBytes)
    assertEquals(16L, scan.discardedBytes)
  }

  @Test
  fun `non-LC profile is rejected`() {
    val blob = makeFrame(profile = PROFILE_MAIN)
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(0, scan.frames)
    assertEquals(0L, scan.validBytes)
    assertEquals(blob.size.toLong(), scan.discardedBytes)
  }

  @Test
  fun `empty input scans as no frames`() {
    val scan = AdtsRecovery.scanBytes(ByteArray(0))
    assertEquals(0, scan.frames)
    assertEquals(0L, scan.validBytes)
    assertEquals(0L, scan.durationMs)
    assertEquals(0L, scan.discardedBytes)
  }

  @Test
  fun `wrong sync word scans as no frames`() {
    val blob = "bad header!!!!!".toByteArray()
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(0, scan.frames)
    assertEquals(0L, scan.validBytes)
    assertEquals(blob.size.toLong(), scan.discardedBytes)
  }

  @Test
  fun `two appended segments scan as one stream`() {
    val first = (0 until 5).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val second = (0 until 7).fold(ByteArray(0)) { acc, _ -> acc + makeFrame() }
    val scan = AdtsRecovery.scanBytes(first + second)
    assertEquals(12, scan.frames)
    assertEquals((first.size + second.size).toLong(), scan.validBytes)
    assertEquals(0L, scan.discardedBytes)
    // 12 * 1024 * 1000 / 48000 = 256 exact
    assertEquals(256L, scan.durationMs)
  }

  @Test
  fun `inconsistent sample rate stops at first segment`() {
    val blob = makeFrame(rateIndex = RATE_INDEX_48K) + makeFrame(rateIndex = RATE_INDEX_441K)
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(1, scan.frames)
    assertEquals(makeFrame().size.toLong(), scan.validBytes)
    assertEquals(48000, scan.sampleRate)
  }

  @Test
  fun `short trailing bytes after one frame are trailing`() {
    val blob = makeFrame(payloadLen = 50) + byteArrayOf(0xFF.toByte(), 0xF0.toByte())
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(1, scan.frames)
    assertEquals(2L, scan.discardedBytes)
  }

  @Test
  fun `crc header frames parse`() {
    val blob = (0 until 3).fold(ByteArray(0)) { acc, _ -> acc + makeFrame(protectionAbsent = false) }
    val scan = AdtsRecovery.scanBytes(blob)
    assertEquals(3, scan.frames)
    assertEquals(0L, scan.discardedBytes)
    assertEquals(blob.size.toLong(), scan.validBytes)
  }

  @Test
  fun `max loss is one frame`() {
    assertEquals(21L, AdtsRecovery.maxLossMs(48000))
  }
}
