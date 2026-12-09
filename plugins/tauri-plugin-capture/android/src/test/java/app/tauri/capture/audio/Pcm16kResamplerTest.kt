package app.tauri.capture.audio

import app.tauri.capture.AdtsRecovery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * T2 S4/S8 (RED first): pure-Kotlin checks for the 48k→16k path.
 *
 * - 48k mono sine 1 kHz passes with amplitude ~= 1.
 * - 10 kHz tone is stopped >= 40 dB (interview AAC is 48 kHz; anything
 *   above the 8 kHz Nyquist of the 16 kHz output must not alias back).
 * - Exact output length floor(N/3); chunked streaming is bit-identical
 *   to one-shot; downmix averages channels.
 * - Cancellation throws between chunks; progress math reuses the ADTS
 *   frame rule (frames*1024*1000/rate).
 *
 * MediaExtractor/MediaCodec glue ([Pcm16kDecoder]) is NOT exercised here:
 * android.media stubs cannot decode on the JVM. T5/E2E exercise it on the
 * emulator with real interview .aac files.
 */
class Pcm16kResamplerTest {

  private fun sine48k(freqHz: Double, frames: Int, amplitude: Float = 1.0f): FloatArray {
    val out = FloatArray(frames)
    for (n in 0 until frames) {
      out[n] = (amplitude * sin(2.0 * PI * freqHz * n / 48_000.0)).toFloat()
    }
    return out
  }

  private fun rms(block: FloatArray, from: Int = 0, until: Int = block.size): Double {
    var sum = 0.0
    for (i in from until until) sum += block[i] * block[i]
    return sqrt(sum / (until - from))
  }

  @Test
  fun `outputFrameCount is floor of N over 3`() {
    assertEquals(0, Pcm16kResampler.outputFrameCount(0))
    assertEquals(0, Pcm16kResampler.outputFrameCount(1))
    assertEquals(0, Pcm16kResampler.outputFrameCount(2))
    assertEquals(1, Pcm16kResampler.outputFrameCount(3))
    assertEquals(1, Pcm16kResampler.outputFrameCount(4))
    assertEquals(1, Pcm16kResampler.outputFrameCount(5))
    assertEquals(2, Pcm16kResampler.outputFrameCount(6))
    assertEquals(16_000, Pcm16kResampler.outputFrameCount(48_000))
    assertEquals(16_000, Pcm16kResampler.outputFrameCount(48_001))
    assertEquals(16_000, Pcm16kResampler.outputFrameCount(48_002))
    assertEquals(16_001, Pcm16kResampler.outputFrameCount(48_003))
  }

  @Test
  fun `one-shot output length matches outputFrameCount`() {
    for (n in listOf(0, 1, 2, 3, 4, 5, 6, 100, 999, 48_000)) {
      val out = Pcm16kResampler.resample48kMonoTo16k(FloatArray(n))
      assertEquals("N=$n", Pcm16kResampler.outputFrameCount(n), out.size)
    }
  }

  @Test
  fun `1kHz passband amplitude is preserved`() {
    val input = sine48k(1_000.0, 48_000)
    val out = Pcm16kResampler.resample48kMonoTo16k(input)
    assertEquals(16_000, out.size)
    // Skip the filter transient; steady-state RMS of amplitude-1 sine is 1/sqrt(2).
    val measured = rms(out, from = 2_000, until = out.size)
    val expected = 1.0 / sqrt(2.0)
    assertEquals("1kHz RMS $measured vs $expected", expected, measured, 0.02 * expected)
  }

  @Test
  fun `10kHz stopband is attenuated by at least 40dB`() {
    val input = sine48k(10_000.0, 48_000)
    val out = Pcm16kResampler.resample48kMonoTo16k(input)
    assertEquals(16_000, out.size)
    val measured = rms(out, from = 2_000, until = out.size)
    val inputRms = 1.0 / sqrt(2.0)
    // >= 40 dB amplitude rejection => output RMS <= input RMS * 0.01.
    assertTrue("10kHz RMS $measured not >=40dB below $inputRms", measured <= inputRms * 0.01)
  }

  @Test
  fun `chunked streaming is identical to one-shot`() {
    val input = sine48k(1_000.0, 48_000)
    val expected = Pcm16kResampler.resample48kMonoTo16k(input)
    val splits = listOf(1_000, 7, 5_000, 13, 48_000 - 1_000 - 7 - 5_000 - 13)
    val stream = Pcm16kResampler.Streaming48kTo16k()
    val chunks = mutableListOf<Float>()
    var offset = 0
    for (len in splits) {
      val part = stream.process(input.copyOfRange(offset, offset + len))
      chunks.addAll(part.toList())
      offset += len
    }
    chunks.addAll(stream.flush().toList())
    assertEquals(48_000, offset)
    assertArrayEquals(expected, chunks.toFloatArray(), 0.0f)
  }

  @Test
  fun `chunked streaming handles single-sample and empty chunks`() {
    val input = sine48k(440.0, 3_000)
    val expected = Pcm16kResampler.resample48kMonoTo16k(input)
    val stream = Pcm16kResampler.Streaming48kTo16k()
    val got = mutableListOf<Float>()
    got.addAll(stream.process(FloatArray(0)).toList())
    for (i in input.indices) {
      got.addAll(stream.process(floatArrayOf(input[i])).toList())
    }
    got.addAll(stream.flush().toList())
    assertArrayEquals(expected, got.toFloatArray(), 0.0f)
  }

  @Test
  fun `downmix averages channels`() {
    val stereo = floatArrayOf(0.5f, -0.5f, 1.0f, 1.0f, -1.0f, 0.0f)
    assertArrayEquals(floatArrayOf(0.0f, 1.0f, -0.5f), Pcm16kResampler.downmixToMono(stereo, 2), 0.0f)
    val mono = floatArrayOf(0.25f, -0.75f)
    assertArrayEquals(mono, Pcm16kResampler.downmixToMono(mono, 1), 0.0f)
  }

  @Test
  fun `downmix rejects bad channel counts`() {
    try {
      Pcm16kResampler.downmixToMono(floatArrayOf(1.0f), 0)
      fail("expected rejection for 0 channels")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message!!.contains("channels"))
    }
    try {
      Pcm16kResampler.downmixToMono(floatArrayOf(1.0f, 2.0f, 3.0f), 2)
      fail("expected rejection for non-multiple length")
    } catch (e: IllegalArgumentException) {
      assertTrue(e.message!!.contains("interleaved"))
    }
  }

  @Test
  fun `non-48k rates are rejected with a clear error`() {
    try {
      Pcm16kResampler.resampleTo16kMono(FloatArray(441), 44_100, 1)
      fail("expected rejection for 44100 Hz")
    } catch (e: IllegalArgumentException) {
      assertTrue("message: ${e.message}", e.message!!.contains("44100"))
      assertTrue("message: ${e.message}", e.message!!.contains("48000"))
    }
  }

  @Test
  fun `48k stereo resamples after downmix`() {
    val mono = sine48k(1_000.0, 4_800)
    val stereo = FloatArray(mono.size * 2) { i -> mono[i / 2] }
    val out = Pcm16kResampler.resampleTo16kMono(stereo, 48_000, 2)
    assertEquals(1_600, out.size)
    val expected = Pcm16kResampler.resample48kMonoTo16k(mono)
    assertArrayEquals(expected, out, 0.0f)
  }

  @Test
  fun `immediate cancellation delivers no chunks`() {
    val pcm = FloatArray(40_000) { 0.1f }
    var delivered = 0
    try {
      Pcm16kChunker.emitInChunks(pcm, 16_000, { true }) { delivered++ }
      fail("expected DecodeCancelledException")
    } catch (e: DecodeCancelledException) {
      // Expected.
    }
    assertEquals(0, delivered)
  }

  @Test
  fun `cancellation between chunks stops the stream`() {
    val pcm = FloatArray(40_000) { 0.1f }
    val delivered = mutableListOf<FloatArray>()
    var calls = 0
    try {
      Pcm16kChunker.emitInChunks(pcm, 16_000, { calls >= 2 }) {
        calls++
        delivered.add(it)
      }
      fail("expected DecodeCancelledException")
    } catch (e: DecodeCancelledException) {
      // Expected after 2 chunks.
    }
    assertEquals(2, delivered.size)
    assertEquals(16_000, delivered[0].size)
    assertEquals(16_000, delivered[1].size)
  }

  @Test
  fun `progress math follows ADTS frame count`() {
    // 100 ADTS frames at 48 kHz: (100*1024*1000+24000)/48000 = 2133 ms.
    val total = Pcm16kProgress.totalMs(100, 48_000)
    assertEquals(AdtsRecovery.framesDurationMs(100, 48_000), total)
    assertEquals(2_133L, total)
    val decoded = Pcm16kProgress.decodedMs(10, 48_000)
    assertEquals(AdtsRecovery.framesDurationMs(10, 48_000), decoded)
    assertEquals(213L, decoded)
    assertEquals(0L, Pcm16kProgress.totalMs(0, 48_000))
  }
}
