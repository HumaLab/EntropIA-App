package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D5: a process kill leaves `transcription-*.pcm32f` bytes behind
 * (~230 MB/h); the next start sweeps files older than the current job
 * and keeps the fresh one.
 */
class TranscriptionCacheSweepTest {

  @Test
  fun `sweep deletes stale tmp and keeps the current job file`() {
    val cache = Files.createTempDirectory("tsweep").toFile()
    try {
      val now = System.currentTimeMillis()
      val stale = File(cache, "transcription-aaa.pcm32f").apply { writeBytes(ByteArray(16)) }
      stale.setLastModified(now - 120_000)
      val fresh = File(cache, "transcription-bbb.pcm32f").apply { writeBytes(ByteArray(16)) }
      fresh.setLastModified(now)
      val other = File(cache, "keep.txt").apply { writeText("x") }
      other.setLastModified(now - 120_000)
      val deleted = sweepStaleTranscriptionCache(cache, now)
      assertEquals(1, deleted)
      assertTrue(!stale.exists())
      assertTrue(fresh.exists())
      assertTrue(other.exists())
    } finally {
      cache.deleteRecursively()
    }
  }
}
