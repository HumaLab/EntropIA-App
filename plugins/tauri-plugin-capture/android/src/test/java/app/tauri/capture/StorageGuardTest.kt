package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T5 S5a pure storage decisions (JVM, no Android imports).
 *
 * Recording is AAC-LC ADTS 48 kHz mono 128 kbps (~59 MB/h measured), so a
 * 200 MB margin covers ~3.4 h before starting and the 50 MB stop margin
 * keeps the file system usable while the recorder drains its buffers.
 */
class StorageGuardTest {

  @Test
  fun `margins cover hours of recording at 128 kbps`() {
    assertEquals(200L * 1024L * 1024L, StorageGuard.MIN_FREE_TO_START_BYTES)
    assertEquals(50L * 1024L * 1024L, StorageGuard.STOP_MARGIN_BYTES)
    // 200 MB / 16 kB/s = 12 800 s (~3.5 h); 50 MB / 16 kB/s = 3200 s (~53 min).
    assertTrue(StorageGuard.MIN_FREE_TO_START_BYTES / StorageGuard.ESTIMATED_BYTES_PER_SEC > 3 * 3600)
    assertTrue(StorageGuard.STOP_MARGIN_BYTES / StorageGuard.ESTIMATED_BYTES_PER_SEC > 30 * 60)
  }

  @Test
  fun `canStart needs the full 200 MB margin`() {
    assertFalse(StorageGuard.canStart(0L))
    assertFalse(StorageGuard.canStart(-1L))
    assertFalse(StorageGuard.canStart(StorageGuard.MIN_FREE_TO_START_BYTES - 1))
    assertTrue(StorageGuard.canStart(StorageGuard.MIN_FREE_TO_START_BYTES))
    assertTrue(StorageGuard.canStart(StorageGuard.MIN_FREE_TO_START_BYTES + 1))
    assertTrue(StorageGuard.canStart(Long.MAX_VALUE))
  }

  @Test
  fun `shouldStop only below the 50 MB margin`() {
    assertTrue(StorageGuard.shouldStop(0L))
    assertTrue(StorageGuard.shouldStop(StorageGuard.STOP_MARGIN_BYTES - 1))
    assertFalse(StorageGuard.shouldStop(StorageGuard.STOP_MARGIN_BYTES))
    assertFalse(StorageGuard.shouldStop(StorageGuard.STOP_MARGIN_BYTES + 1))
    assertFalse(StorageGuard.shouldStop(StorageGuard.MIN_FREE_TO_START_BYTES))
  }

  @Test
  fun `minutesLeft divides by the estimated bitrate`() {
    val rate = StorageGuard.ESTIMATED_BYTES_PER_SEC
    assertEquals(30L, StorageGuard.minutesLeft(30L * 60L * rate, rate))
    assertEquals(29L, StorageGuard.minutesLeft(30L * 60L * rate - 1, rate))
    assertEquals(1L, StorageGuard.minutesLeft(60L * rate, rate))
    assertEquals(0L, StorageGuard.minutesLeft(60L * rate - 1, rate))
    assertEquals(0L, StorageGuard.minutesLeft(0L, rate))
    assertEquals(0L, StorageGuard.minutesLeft(-100L, rate))
    assertEquals(0L, StorageGuard.minutesLeft(60L * rate, 0L))
    assertEquals(0L, StorageGuard.minutesLeft(60L * rate, -5L))
  }

  @Test
  fun `warning threshold is 30 minutes`() {
    assertEquals(30L, StorageGuard.LOW_SPACE_WARNING_MINUTES)
  }
}
