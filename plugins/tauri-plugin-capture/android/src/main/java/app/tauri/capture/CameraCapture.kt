package app.tauri.capture

import android.app.Activity
import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Photo helpers for the T3 document session and T4 photo item.
 *
 * All photos live in `filesDir/photos/` and never leave the app's private
 * storage. Document pages use the `doc-` prefix, single photos `photo-`
 * and editor outputs `edit-`.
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
   * Whether the file carries any GPS location tags.
   */
  fun hasLocation(file: File): Boolean {
    return try {
      val exif = ExifInterface(file.absolutePath)
      exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) != null ||
        exif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) != null
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Writes location into EXIF only (pixels untouched): lat/lon,
   * altitude when known, the horizontal accuracy as
   * `GPSHPositioningError` when known (whole meters, so an approximate
   * fix is honest about its own error), and the GPS UTC
   * timestamp/datastamp.
   */
  fun writeLocation(file: File, fix: GpsLocation.Fix): Boolean {
    return try {
      if (!file.isFile) return false
      val exif = ExifInterface(file.absolutePath)
      exif.setLatLong(fix.latitude, fix.longitude)
      fix.altitude?.let { alt ->
        try {
          if (alt.isFinite()) {
            val num = kotlin.math.round(kotlin.math.abs(alt) * 100.0).toLong()
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "$num/100")
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (alt >= 0) "0" else "1")
          }
        } catch (_: Exception) {
        }
      }
      fix.accuracyM?.let { accuracy ->
        try {
          // Whole meters: the coarse fallback (up to 500 m) stays
          // readable by any EXIF reader, no sub-meter pretense.
          if (accuracy.isFinite() && accuracy >= 0f) {
            val meters = accuracy.coerceAtLeast(1f).roundToInt().toLong()
            exif.setAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR, "$meters/1")
          }
        } catch (_: Exception) {
        }
      }
      try {
        exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, GpsLocation.formatGpsDateStamp(fix.timestampMs))
        exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, GpsLocation.formatGpsTimestamp(fix.timestampMs))
      } catch (_: Exception) {
      }
      exif.saveAttributes()
      true
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Copies GPS tags from [src] to [dest] (EXIF-only). Returns true when
   * the source carried location. Used by edits with GPS on: the edited
   * version keeps the original's location.
   */
  fun copyLocation(src: File, dest: File): Boolean {
    return try {
      val srcExif = ExifInterface(src.absolutePath)
      val lat = srcExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE) ?: return false
      val lon = srcExif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE) ?: return false
      val destExif = ExifInterface(dest.absolutePath)
      destExif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, lat)
      destExif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, lon)
      val tags = listOf(
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_DOP
      )
      for (tag in tags) {
        try {
          val value = srcExif.getAttribute(tag)
          if (value != null) destExif.setAttribute(tag, value)
        } catch (_: Exception) {
        }
      }
      destExif.saveAttributes()
      true
    } catch (_: Exception) {
      false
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
   *
   * T4 S2 GPS: with [gpsEnabled] and a fresh [fix], the precise location
   * is written afterwards via EXIF only (pixels still untouched). With GPS
   * off, or without a fresh fix, any location present is stripped.
   */
  fun postProcessCapture(file: File): Boolean {
    return postProcessCapture(file, false, null, System.currentTimeMillis())
  }

  fun postProcessCapture(
    file: File,
    gpsEnabled: Boolean,
    fix: GpsLocation.Fix?,
    nowMs: Long
  ): Boolean {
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
        if (GpsLocation.shouldWriteLocation(gpsEnabled, fix, nowMs) && fix != null) {
          writeLocation(file, fix)
        } else if (gpsEnabled && fix == null) {
          // GPS on but no fix: make sure nothing lingers (already stripped).
        }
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
          if (file.delete()) tmp.renameTo(file) else return false
        } catch (_: Exception) {
          return false
        }
        if (GpsLocation.shouldWriteLocation(gpsEnabled, fix, nowMs) && fix != null) {
          writeLocation(file, fix)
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

}
