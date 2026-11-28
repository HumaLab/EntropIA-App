package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * T15 P2: the preview/thumbnail cache (`cacheDir/thumbs/`) is bounded
 * and orphan-aware. Pure `java.io.File` logic (no Bitmap/Android), so
 * it runs on the JVM suite:
 * - [ThumbCache.evictIfNeeded] caps the dir at ~150 MB by deleting the
 *   least-recently-modified files first (untouched orphans age out
 *   first); under the cap nothing is deleted.
 * - [ThumbCache.invalidate] removes only the thumbs of one source file
 *   (both preview sizes) and never touches the originals or siblings.
 */
class ThumbCacheTest {

  private fun cacheDir(): File = Files.createTempDirectory("thumb-cache-test").toFile()

  private fun thumb(dir: File, name: String, bytes: Int, ageMs: Long): File {
    val thumbs = File(dir, "thumbs").apply { mkdirs() }
    val file = File(thumbs, name)
    file.writeBytes(ByteArray(bytes) { 0x7F })
    file.setLastModified(System.currentTimeMillis() - ageMs)
    return file
  }

  @Test
  fun `thumb name nests the preview size beside the source stem`() {
    assertEquals(
      "photo-20240101-abcd-512.jpg",
      ThumbCache.thumbNameFor("photo-20240101-abcd.jpg", 512)
    )
    assertEquals(
      "photo-20240101-abcd-1600.jpg",
      ThumbCache.thumbNameFor("photo-20240101-abcd.jpg", 1600)
    )
  }

  @Test
  fun `eviction deletes the oldest first until under the cap`() {
    val dir = cacheDir()
    try {
      thumb(dir, "old-512.jpg", 400, 30_000)
      thumb(dir, "mid-512.jpg", 400, 20_000)
      thumb(dir, "new-512.jpg", 400, 10_000)
      val freed = ThumbCache.evictIfNeeded(dir, maxBytes = 800)
      assertTrue("must free at least one file", freed >= 400)
      assertFalse(File(File(dir, "thumbs"), "old-512.jpg").exists())
      assertTrue(File(File(dir, "thumbs"), "new-512.jpg").exists())
      val total = File(File(dir, "thumbs"), ".").listFiles()!!.sumOf { it.length() }
      assertTrue("must end under the cap, was $total", total <= 800)
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `eviction under the cap deletes nothing`() {
    val dir = cacheDir()
    try {
      val file = thumb(dir, "keep-512.jpg", 100, 10_000)
      val freed = ThumbCache.evictIfNeeded(dir, maxBytes = ThumbCache.MAX_CACHE_BYTES)
      assertEquals(0, freed)
      assertTrue(file.exists())
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `invalidate removes only that source's thumbs and never the original`() {
    val dir = cacheDir()
    try {
      val original = File(dir, "photo-20240101-abcd.jpg")
      original.writeBytes(ByteArray(16) { 0x1 })
      thumb(dir, "photo-20240101-abcd-512.jpg", 100, 10_000)
      thumb(dir, "photo-20240101-abcd-1600.jpg", 100, 10_000)
      thumb(dir, "photo-20240102-zzzz-512.jpg", 100, 10_000)
      val removed = ThumbCache.invalidate(dir, "photo-20240101-abcd.jpg")
      assertEquals(2, removed)
      assertFalse(File(File(dir, "thumbs"), "photo-20240101-abcd-512.jpg").exists())
      assertFalse(File(File(dir, "thumbs"), "photo-20240101-abcd-1600.jpg").exists())
      assertTrue(File(File(dir, "thumbs"), "photo-20240102-zzzz-512.jpg").exists())
      assertTrue("the original is never touched", original.exists())
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `invalidate ignores traversal and unknown sources`() {
    val dir = cacheDir()
    try {
      val kept = thumb(dir, "keep-512.jpg", 100, 10_000)
      assertEquals(0, ThumbCache.invalidate(dir, "../keep-512.jpg"))
      assertEquals(0, ThumbCache.invalidate(dir, "missing.jpg"))
      assertTrue(kept.exists())
    } finally {
      dir.deleteRecursively()
    }
  }
}
