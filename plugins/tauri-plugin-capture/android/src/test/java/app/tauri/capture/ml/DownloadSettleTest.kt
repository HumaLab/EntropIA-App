package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T15 P2: a download that finished `Installed` reports `installed`
 * even when the cancel flag landed a moment too late. Pure decision
 * ([settleDownloadOutcome]), pinned here so a late cancel can never
 * steal a finished install.
 */
class DownloadSettleTest {

  @Test
  fun `installed wins over a late cancel`() {
    val settled = settleDownloadOutcome(
      DownloadResult.Installed, cancelled = true, bytesDone = 1024
    )
    assertTrue(settled is DownloadResult.Installed)
  }

  @Test
  fun `installed without cancel stays installed`() {
    val settled = settleDownloadOutcome(
      DownloadResult.Installed, cancelled = false, bytesDone = 1024
    )
    assertTrue(settled is DownloadResult.Installed)
  }

  @Test
  fun `cancelled download with the flag stays cancelled`() {
    val settled = settleDownloadOutcome(
      DownloadResult.Cancelled(512), cancelled = true, bytesDone = 512
    )
    assertEquals(DownloadResult.Cancelled(512), settled)
  }

  @Test
  fun `genuine failure without cancel stays failed`() {
    val settled = settleDownloadOutcome(
      DownloadResult.Failed("boom"), cancelled = false, bytesDone = 0
    )
    assertEquals(DownloadResult.Failed("boom"), settled)
  }

  @Test
  fun `checksum mismatch without cancel stays a mismatch`() {
    val settled = settleDownloadOutcome(
      DownloadResult.ChecksumMismatch, cancelled = false, bytesDone = 100
    )
    assertTrue(settled is DownloadResult.ChecksumMismatch)
  }
}
