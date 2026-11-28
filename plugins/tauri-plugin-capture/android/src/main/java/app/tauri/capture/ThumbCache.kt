package app.tauri.capture

import java.io.File

/**
 * T15 P2: bounded, orphan-aware bookkeeping for the preview/thumbnail
 * cache (`cacheDir/thumbs/<stem>-<dim>.jpg`, written by
 * [Thumbnails.make]). Pure `java.io.File` logic (no Bitmap/Android),
 * so the contract is pinned in the JVM suite ([ThumbCacheTest]):
 *
 * - [evictIfNeeded] caps the dir at [MAX_CACHE_BYTES] (~150 MB) by
 *   deleting the least-recently-modified files first. Orphans (thumbs
 *   of deleted photos) are never touched again, so their mtime ages
 *   and they evict first. Cheap: one directory listing plus lengths,
 *   early-out while under the cap; callers run it off the main thread
 *   ([Thumbnails.make] already runs on a daemon thread).
 * - [invalidate] removes only the thumbs of one source file (every
 *   preview size) when that file is deleted or replaced. It only ever
 *   deletes inside `thumbs/` and only names derived from the source
 *   stem: the originals are never touched.
 */
object ThumbCache {

  /** T15 P2: the thumbs dir never grows past ~150 MB. */
  const val MAX_CACHE_BYTES = 150L * 1024 * 1024

  fun thumbsDir(cacheDir: File): File = File(cacheDir, "thumbs")

  /**
   * Cache file name for one source plus preview size:
   * `photo-20240101-abcd.jpg` at 512 -> `photo-20240101-abcd-512.jpg`.
   * The stem is flattened to a bare file name, so a hostile `srcName`
   * can never escape `thumbs/` ([invalidate] relies on this).
   */
  fun thumbNameFor(srcName: String, maxDim: Int): String {
    val base = File(srcName).name.substringBeforeLast(".")
    val stem = base.ifEmpty { "thumb" }
    return "$stem-$maxDim.jpg"
  }

  /**
   * Drops every cached preview of [srcName] (any size). Returns how
   * many files were removed. Never touches anything outside `thumbs/`
   * and never the source file itself.
   */
  fun invalidate(cacheDir: File, srcName: String): Int {
    val stem = File(srcName).name.substringBeforeLast(".")
    if (stem.isEmpty() || stem.contains(File.separator)) return 0
    val dir = thumbsDir(cacheDir)
    if (!dir.isDirectory) return 0
    var removed = 0
    val files = try {
      dir.listFiles().orEmpty()
    } catch (_: Exception) {
      return 0
    }
    for (file in files) {
      try {
        val name = file.name
        if (file.isFile && name.startsWith("$stem-") && name.endsWith(".jpg")) {
          if (file.delete()) removed += 1
        }
      } catch (_: Exception) {
      }
    }
    return removed
  }

  /**
   * Least-recently-modified eviction down to [maxBytes]. Returns the
   * bytes freed (0 when already under the cap). Deletes oldest first;
   * a failure to delete one file never aborts the pass.
   */
  fun evictIfNeeded(cacheDir: File, maxBytes: Long = MAX_CACHE_BYTES): Long {
    val dir = thumbsDir(cacheDir)
    if (!dir.isDirectory) return 0
    val files = try {
      dir.listFiles { file -> file.isFile }?.toList().orEmpty()
    } catch (_: Exception) {
      return 0
    }
    var total = 0L
    for (file in files) {
      total += try {
        file.length()
      } catch (_: Exception) {
        0L
      }
    }
    if (total <= maxBytes) return 0
    val byAge = try {
      files.sortedBy { file ->
        try {
          file.lastModified()
        } catch (_: Exception) {
          0L
        }
      }
    } catch (_: Exception) {
      return 0
    }
    var freed = 0L
    for (file in byAge) {
      if (total <= maxBytes) break
      val size = try {
        file.length()
      } catch (_: Exception) {
        0L
      }
      try {
        if (file.delete()) {
          freed += size
          total -= size
        }
      } catch (_: Exception) {
      }
    }
    return freed
  }
}
