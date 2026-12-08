package app.tauri.capture

import app.tauri.capture.ml.ModelFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.InputStream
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
  fun `mismatch is never a clean install`() {
    assertEquals("installed", CapturePlugin.installFilesStatus(true, false, false))
    assertEquals("installed", CapturePlugin.installFilesStatus(true, false, true))
    assertEquals("checksumMismatch", CapturePlugin.installFilesStatus(true, true, false))
    assertEquals("checksumMismatch", CapturePlugin.installFilesStatus(true, true, true))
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

  // R1-001: the ambiguous-name picker path reads at most the largest
  // catalog size instead of `readBytes()` on the whole document.
  @Test
  fun `bounded read accepts an exact-size stream`() {
    val payload = ByteArray(4096) { it.toByte() }
    assertArrayEquals(payload, CapturePlugin.readBoundedBytes(payload.inputStream(), 4096L))
  }

  @Test
  fun `bounded read rejects an oversize stream without draining it`() {
    val limit = 1024L
    var bytesTaken = 0L
    val endless = object : InputStream() {
      override fun read(): Int {
        bytesTaken++
        if (bytesTaken > limit + 65536) throw AssertionError("read past the bound")
        return 0x41
      }
    }
    assertNull(CapturePlugin.readBoundedBytes(endless, limit))
    assert(bytesTaken <= limit + 8192) { "read $bytesTaken bytes with limit $limit" }
  }
}
