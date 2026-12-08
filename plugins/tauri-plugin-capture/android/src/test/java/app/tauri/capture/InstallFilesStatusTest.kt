package app.tauri.capture

import app.tauri.capture.ml.ModelFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.MessageDigest
import java.util.Random

/**
 * T53 S4/S7: pure outcome decision for the multi-file picker install
 * (every catalog file present and verified reads `installed`; a
 * verified subset with no errors reads `partial`; wrong bytes read
 * `checksumMismatch`; any other failure reads `failed`).
 */
class InstallFilesStatusTest {

  @Test
  fun `complete install wins over any error flag`() {
    assertEquals("installed", CapturePlugin.installFilesStatus(true, false, false))
    assertEquals("installed", CapturePlugin.installFilesStatus(true, true, true))
  }

  @Test
  fun `wrong bytes read checksumMismatch while files are missing`() {
    assertEquals("checksumMismatch", CapturePlugin.installFilesStatus(false, true, false))
    assertEquals("checksumMismatch", CapturePlugin.installFilesStatus(false, true, true))
  }

  @Test
  fun `other failures read failed while files are missing`() {
    assertEquals("failed", CapturePlugin.installFilesStatus(false, false, true))
  }

  @Test
  fun `a clean subset reads partial`() {
    assertEquals("partial", CapturePlugin.installFilesStatus(false, false, false))
  }

  private fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

  private fun payload(size: Int, seed: Long): ByteArray {
    val rnd = Random(seed)
    return ByteArray(size).also { rnd.nextBytes(it) }
  }

  @Test
  fun `shared HF name disambiguates by content`() {
    val det = payload(1024, 1L)
    val rec = payload(2048, 2L)
    val candidates = listOf(
      ModelFile("det.onnx", "https://example.invalid/resolve/abc/inference.onnx", det.size.toLong(), sha256Hex(det)),
      ModelFile("rec.onnx", "https://example.invalid/resolve/def/inference.onnx", rec.size.toLong(), sha256Hex(rec))
    )
    assertEquals("det.onnx", CapturePlugin.matchCandidateByBytes(candidates, det)?.name)
    assertEquals("rec.onnx", CapturePlugin.matchCandidateByBytes(candidates, rec)?.name)
  }

  @Test
  fun `bytes matching no candidate read null`() {
    val det = payload(1024, 1L)
    val other = payload(1024, 9L)
    val candidates = listOf(
      ModelFile("det.onnx", "https://example.invalid/resolve/abc/inference.onnx", det.size.toLong(), sha256Hex(det))
    )
    assertNull(CapturePlugin.matchCandidateByBytes(candidates, other))
    assertNull(CapturePlugin.matchCandidateByBytes(candidates, ByteArray(0)))
    assertNull(CapturePlugin.matchCandidateByBytes(emptyList(), det))
  }
}
