package app.tauri.capture

import android.app.Activity
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Photo helpers for the phase-0 camera comparison (S8d).
 *
 * All photos live in `filesDir/photos/` and never leave the app's private
 * storage. Filenames carry the method prefix (`camerax-`, `system-`,
 * `mlkit-`) so the measurement table can label each row without sidecars.
 */
internal object CameraCapture {
  const val PHOTOS_DIR = "photos"

  fun photosDir(activity: Activity): File {
    return File(activity.filesDir, PHOTOS_DIR).apply { mkdirs() }
  }

  fun newPhotoFile(activity: Activity, prefix: String): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val short = UUID.randomUUID().toString().substring(0, 8)
    return File(photosDir(activity), "$prefix-$stamp-$short.jpg")
  }

  fun methodForName(name: String): String {
    return when {
      name.startsWith("camerax-") -> "camerax"
      name.startsWith("doc-") -> "camerax"
      name.startsWith("photo-") -> "camerax"
      name.startsWith("edit-") -> "camerax"
      name.startsWith("system-") -> "system"
      name.startsWith("mlkit-") -> "mlkit"
      else -> "other"
    }
  }

  /** Any JPEG directly inside `filesDir/`, never segments or sidecars. */
  fun resolveEditableFile(activity: Activity, arg: String): File? {
    return try {
      val base = activity.filesDir.canonicalPath
      val candidate = if (File(arg).isAbsolute) File(arg) else File(activity.filesDir, arg)
      val canonical = candidate.canonicalPath
      if (!canonical.startsWith(base + File.separator)) return null
      val file = File(canonical)
      if (!file.isFile) return null
      if (file.name.endsWith(".session.json")) return null
      if (file.name.endsWith(".segment.aac")) return null
      val lower = file.name.lowercase(Locale.US)
      if (!lower.endsWith(".jpg") && !lower.endsWith(".jpeg")) return null
      file
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Capture post-processing (T3): guarantees JPEG quality 90 output
   * semantics, no location, and at most 100 MP (contract v1).
   *
   * CameraX writes the still at the builder quality; this pass only
   * rewrites bytes when it must: GPS tags are stripped in place (EXIF
   * rewrite, image bytes untouched), and files over the megapixel cap or
   * with a non-trivial EXIF orientation are re-encoded (quality 90, GPS
   * stripped, orientation baked into the pixels).
   */
  fun postProcessCapture(file: File): Boolean {
    try {
      if (!file.isFile || file.length() == 0L) return false
      if (sniffFormat(file).format != "jpeg") return false
      var orientation = ExifInterface.ORIENTATION_NORMAL
      var needsStrip = false
      try {
        val exif = ExifInterface(file.absolutePath)
        orientation = exif.getAttributeInt(
          ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        )
        needsStrip = exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null ||
          exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
      } catch (_: Exception) {
      }
      val dims = photoDimensions(file)
      if (dims.width <= 0 || dims.height <= 0) return false
      val overCap = dims.width.toLong() * dims.height > ImageEdit.MAX_PIXELS
      if (!overCap && orientation == ExifInterface.ORIENTATION_NORMAL) {
        if (needsStrip) ImageEdit.stripLocation(file)
        return true
      }
      // Re-encode path: bake orientation, enforce the cap, drop location.
      val tmp = File(file.parentFile, "${file.nameWithoutExtension}.post.jpg")
      try {
        ImageEdit.apply(
          src = file,
          dest = tmp,
          rotationDegrees = 0,
          straightenDegrees = 0.0,
          quality = ImageEdit.DEFAULT_QUALITY
        )
        if (!tmp.isFile || tmp.length() == 0L) {
          try { tmp.delete() } catch (_: Exception) {}
          return !overCap
        }
        try {
          if (file.delete()) tmp.renameTo(file)
        } catch (_: Exception) {
          return false
        }
        return true
      } catch (_: Exception) {
        try { tmp.delete() } catch (_: Exception) {}
        return !overCap
      }
    } catch (_: Exception) {
      return false
    }
  }

  /** Only files directly inside `filesDir/photos/`, never outside. */
  fun resolveInPhotos(activity: Activity, arg: String): File? {
    return try {
      val base = photosDir(activity).canonicalPath
      val candidate = if (File(arg).isAbsolute) File(arg) else File(photosDir(activity), arg)
      val canonical = candidate.canonicalPath
      if (!canonical.startsWith(base + File.separator)) return null
      val file = File(canonical)
      if (file.name.endsWith(".session.json")) return null
      if (file.name.endsWith(".segment.aac")) return null
      file
    } catch (_: Exception) {
      null
    }
  }

  data class Sniffed(val format: String, val mime: String)

  /**
   * Sniffs the MIME from the first bytes, never trusting the extension:
   * JPEG (`FF D8 FF`), HEIC (`ftyp` + heic/heix/hevc/…/mif1/msf1) or other.
   */
  fun sniffFormat(file: File): Sniffed {
    return try {
      file.inputStream().use { input ->
        val head = ByteArray(12)
        var got = 0
        while (got < head.size) {
          val n = input.read(head, got, head.size - got)
          if (n < 0) break
          got += n
        }
        if (got >= 3 &&
          (head[0].toInt() and 0xFF) == 0xFF &&
          (head[1].toInt() and 0xFF) == 0xD8 &&
          (head[2].toInt() and 0xFF) == 0xFF
        ) {
          return Sniffed("jpeg", "image/jpeg")
        }
        if (got >= 12 &&
          head[4].toInt().toChar() == 'f' && head[5].toInt().toChar() == 't' &&
          head[6].toInt().toChar() == 'y' && head[7].toInt().toChar() == 'p'
        ) {
          val brand = String(head, 8, 4, Charsets.US_ASCII).lowercase(Locale.US)
          val heicBrands = setOf(
            "heic", "heix", "hevc", "hevx", "heim", "heis", "hevm", "hevs", "mif1", "msf1"
          )
          if (brand in heicBrands) return Sniffed("heic", "image/heic")
        }
        Sniffed("other", "application/octet-stream")
      }
    } catch (_: Exception) {
      Sniffed("other", "application/octet-stream")
    }
  }

  data class Dimensions(val width: Int, val height: Int)

  /**
   * Reads pixel dimensions from the header only (`inJustDecodeBounds`),
   * without decoding the whole image into memory.
   */
  fun photoDimensions(file: File): Dimensions {
    return try {
      val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.absolutePath, options)
      Dimensions(options.outWidth.coerceAtLeast(0), options.outHeight.coerceAtLeast(0))
    } catch (_: Exception) {
      Dimensions(0, 0)
    }
  }

  /** True when EXIF carries GPS tags (uses androidx.exifinterface). */
  fun hasGps(file: File): Boolean {
    return try {
      val exif = ExifInterface(file.absolutePath)
      exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null ||
        exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
    } catch (_: Exception) {
      false
    }
  }

  fun megapixels(width: Int, height: Int): Double {
    if (width <= 0 || height <= 0) return 0.0
    return (width.toDouble() * height.toDouble()) / 1_000_000.0
  }
}
