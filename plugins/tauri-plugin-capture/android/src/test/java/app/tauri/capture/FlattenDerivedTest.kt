package app.tauri.capture

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JD-A-008: the flattened JPEG replaces the geometric fallback only
 * after a complete, successful write (temp file in the same dir +
 * atomic rename). A failed or throwing compression must leave the
 * geometric edit byte-identical and no temp file behind.
 */
class FlattenDerivedTest {

  private fun fixture(): Pair<File, ByteArray> {
    val dir = Files.createTempDirectory("flatten-derived").toFile()
    val dest = File(dir, "edit_1.jpg")
    val geometric = ByteArray(4096) { (it * 31 % 251).toByte() }
    dest.writeBytes(geometric)
    return Pair(dest, geometric)
  }

  private fun leftovers(dest: File): List<String> =
    dest.parentFile!!.listFiles()!!.map { it.name }.filter { it != dest.name }

  @Test
  fun `a failed compression keeps the geometric edit intact`() {
    val (dest, geometric) = fixture()
    val ok = CapturePlugin.writeReplacing(dest) { stream ->
      stream.write(byteArrayOf(1, 2, 3)) // partial bytes, then failure
      false
    }
    assertFalse(ok)
    assertArrayEquals(geometric, dest.readBytes())
    assertEquals(emptyList<String>(), leftovers(dest))
  }

  @Test
  fun `a throwing compression (disk full) keeps the geometric edit intact`() {
    val (dest, geometric) = fixture()
    val ok = CapturePlugin.writeReplacing(dest) { stream ->
      stream.write(byteArrayOf(9, 9))
      throw IOException("ENOSPC")
    }
    assertFalse(ok)
    assertArrayEquals(geometric, dest.readBytes())
    assertEquals(emptyList<String>(), leftovers(dest))
  }

  @Test
  fun `a failed sync keeps the geometric edit intact`() {
    val (dest, geometric) = fixture()
    val ok = CapturePlugin.writeReplacing(
      dest,
      sync = { throw java.io.SyncFailedException("EIO") },
    ) { stream ->
      stream.write(ByteArray(1000) { 7 })
      true
    }
    assertFalse(ok)
    assertArrayEquals(geometric, dest.readBytes())
    assertEquals(emptyList<String>(), leftovers(dest))
  }

  @Test
  fun `a failed close keeps the geometric edit intact`() {
    val (dest, geometric) = fixture()
    val ok = CapturePlugin.writeReplacing(
      dest,
      open = { f ->
        object : FileOutputStream(f) {
          override fun close() {
            super.close()
            throw IOException("EIO on close")
          }
        }
      },
    ) { stream ->
      stream.write(ByteArray(1000) { 7 })
      true
    }
    assertFalse(ok)
    assertArrayEquals(geometric, dest.readBytes())
    assertEquals(emptyList<String>(), leftovers(dest))
  }

  @Test
  fun `a successful write replaces the file atomically`() {
    val (dest, _) = fixture()
    val flat = ByteArray(1000) { 7 }
    val ok = CapturePlugin.writeReplacing(dest) { stream ->
      stream.write(flat)
      true
    }
    assertTrue(ok)
    assertArrayEquals(flat, dest.readBytes())
    assertEquals(emptyList<String>(), leftovers(dest))
  }
}
