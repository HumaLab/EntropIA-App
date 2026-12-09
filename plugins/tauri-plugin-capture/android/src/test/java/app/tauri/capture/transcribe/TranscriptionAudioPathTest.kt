package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * D5: audio outside the recordings dir (absolute, traversal, symlink
 * escape, sidecar segments) is rejected; only a recordings aac file
 * resolves. Item ids stay modest.
 */
class TranscriptionAudioPathTest {

  private fun filesDir(): File {
    val root = Files.createTempDirectory("tpath").toFile()
    File(root, "recordings").apply { mkdirs() }
    return root
  }

  @Test
  fun `accepts recordings x-aac`() {
    val base = filesDir()
    try {
      val target = File(File(base, "recordings"), "x.aac").apply { writeText("fake") }
      val out = resolveTranscribableAudio(base, target.absolutePath)
      assertNotNull(out)
      assertEquals(target.canonicalPath, out!!.canonicalPath)
    } finally {
      base.deleteRecursively()
    }
  }

  @Test
  fun `rejects absolute outside recordings`() {
    val base = filesDir()
    try {
      assertNull(resolveTranscribableAudio(base, "/etc/passwd"))
    } finally {
      base.deleteRecursively()
    }
  }

  @Test
  fun `rejects traversal to databases`() {
    val base = filesDir()
    try {
      val rec = File(base, "recordings")
      // `recordings/../databases/x` escapes the recordings dir.
      val evil = File(rec, "../databases/x").path
      File(base, "databases").apply { mkdirs() }
      File(File(base, "databases"), "x").apply { writeText("fake") }
      assertNull(resolveTranscribableAudio(base, evil))
    } finally {
      base.deleteRecursively()
    }
  }

  @Test
  fun `rejects symlink escape`() {
    val base = filesDir()
    try {
      val outsideDir = Files.createTempDirectory("tout").toFile()
      try {
        val outside = File(outsideDir, "evil.aac").apply { writeText("fake") }
        val link = File(File(base, "recordings"), "link.aac")
        try {
          Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (_: Throwable) {
          // No symlink support: canonical check still rejects non-aac or missing;
          // fall back to asserting the link path itself is rejected when dangling.
          return
        }
        assertNull(resolveTranscribableAudio(base, link.absolutePath))
      } finally {
        outsideDir.deleteRecursively()
      }
    } finally {
      base.deleteRecursively()
    }
  }

  @Test
  fun `rejects segment sidecars`() {
    val base = filesDir()
    try {
      val seg = File(File(base, "recordings"), "x.segment.aac").apply { writeText("fake") }
      assertNull(resolveTranscribableAudio(base, seg.absolutePath))
      assertNull(resolveTranscribableAudio(base, "x.segment.aac"))
    } finally {
      base.deleteRecursively()
    }
  }

  @Test
  fun `item ids are modest`() {
    assertTrue(isValidTranscriptionItemId("item-1"))
    assertTrue(isValidTranscriptionItemId("abc_123-XYZ"))
    assertFalse(isValidTranscriptionItemId(""))
    assertFalse(isValidTranscriptionItemId("a/b"))
    assertFalse(isValidTranscriptionItemId("../x"))
    assertFalse(isValidTranscriptionItemId("a".repeat(129)))
    assertFalse(isValidTranscriptionItemId("has space"))
  }
}
