package app.tauri.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import app.tauri.capture.raster.BlackWhite
import app.tauri.capture.raster.Enhance
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Filter for the EDITED output only (T8 S6a): `ORIGINAL` leaves the pixels
 * exactly as the pre-filter pipeline produced them (the default, and the
 * only option for photos); `ENHANCED` lifts the paper and the ink;
 * `BW` binarizes to pure black and white. The original file is never
 * touched: the filter runs on the edited bitmap before it is encoded.
 * The wire values are `original | enhanced | bw`.
 */
enum class EditFilter(val wire: String, val isOriginal: Boolean) {
  ORIGINAL("original", true),
  ENHANCED("enhanced", false),
  BW("bw", false);

  companion object {
    /** Missing (null) means ORIGINAL; anything else unknown is rejected. */
    fun parse(value: String?): EditFilter {
      if (value == null) return ORIGINAL
      return when (value) {
        "original" -> ORIGINAL
        "enhanced" -> ENHANCED
        "bw" -> BW
        else -> throw ImageEdit.EditFailure("Filtro no válido: $value")
      }
    }
  }
}

/**
 * Pure crop-corner math for the page editor (T3, S2c). No Android
 * dependencies: the executable spec lives in the mirrored Vitest suite
 * (`apps/mobile/src/lib/image-edit.test.ts`) and in the JVM suite
 * (`src/test/.../EditMathTest.kt`). Keep the three files in sync by hand.
 *
 * Coordinates are normalized to [0, 1] relative to the source image.
 * A quad winds [topLeft, topRight, bottomRight, bottomLeft].
 */
object EditMath {
  data class NPoint(val x: Double, val y: Double)

  fun clampUnit(value: Double): Double = value.coerceIn(0.0, 1.0)

  fun normalizeRotation(degrees: Double): Double {
    val wrapped = degrees % 360.0
    return if (wrapped < 0) wrapped + 360.0 else wrapped
  }

  /** Quarter turns for a right-angle rotation (0-3). */
  fun rotationSteps(degrees: Double): Int {
    return (kotlin.math.round(normalizeRotation(degrees) / 90.0).toInt()) % 4
  }

  /**
   * Orders four unordered normalized corners as [TL, TR, BR, BL].
   * Throws [IllegalArgumentException] unless given exactly four points.
   */
  fun orderCorners(points: List<NPoint>): List<NPoint> {
    require(points.size == 4) { "orderCorners needs exactly four points" }
    val cx = points.sumOf { it.x } / 4.0
    val cy = points.sumOf { it.y } / 4.0
    val top = points.filter { it.y <= cy }.sortedBy { it.x }
    val bottom = points.filter { it.y > cy }.sortedBy { it.x }
    if (top.size == 2 && bottom.size == 2) {
      return listOf(top[0], top[1], bottom[1], bottom[0])
    }
    // Degenerate layout (e.g. nearly collinear): angular fallback.
    val sorted = points.sortedBy { atan2(it.y - cy, it.x - cx) }
    var start = 0
    for (i in 1 until sorted.size) {
      val a = sorted[i]
      val b = sorted[start]
      if (a.y < b.y || (a.y == b.y && a.x < b.x)) start = i
    }
    return (0 until 4).map { sorted[(start + it) % 4] }
  }

  /** Shoelace area of a quad (absolute, in unit²). */
  fun quadArea(quad: List<NPoint>): Double {
    if (quad.size != 4) return 0.0
    var sum = 0.0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      sum += a.x * b.y - b.x * a.y
    }
    return abs(sum) / 2.0
  }

  /** True when the corners are distinct, in range, and non-degenerate. */
  fun isValidQuad(quad: List<NPoint>): Boolean {
    if (quad.size != 4) return false
    for (p in quad) {
      if (!(p.x in 0.0..1.0 && p.y in 0.0..1.0)) return false
    }
    val distinct = quad.map { "${"%.6f".format(it.x)},${"%.6f".format(it.y)}" }.toSet().size == 4
    if (!distinct) return false
    return quadArea(quad) > 1e-6
  }

  /** Clamps a straightening angle to ±[maxDegrees] (ImageEdit straighten bound). */
  fun clampStraighten(degrees: Double, maxDegrees: Double = 15.0): Double =
    degrees.coerceIn(-maxDegrees, maxDegrees)

  /** Axis-aligned rect to a [TL, TR, BR, BL] quad. */
  fun rectToQuad(x: Double, y: Double, width: Double, height: Double): List<NPoint> {
    return listOf(
      NPoint(x, y),
      NPoint(x + width, y),
      NPoint(x + width, y + height),
      NPoint(x, y + height)
    )
  }
}

/**
 * Native page editor (T3/T4): crop (four-corner perspective or rectangle),
 * straighten (small angle) and rotate 90° steps. The transform runs on
 * Android Bitmap/Matrix, streams to a NEW JPEG file (default quality 90),
 * bakes the EXIF orientation into the pixels and writes no location: the
 * original file is only read, never written.
 *
 * Contract cap: images stay at or below 100 megapixels.
 */
object ImageEdit {
  const val MAX_MEGAPIXELS = 100.0
  const val MAX_PIXELS = 100_000_000L
  const val DEFAULT_QUALITY = 90
  /** Straightening is a small-angle fix; larger turns use rotation. */
  const val MAX_STRAIGHTEN_DEGREES = 15.0
  /**
   * Memory cap for the filtered edited output (T8 S6a): filtered pixels
   * stay at or below 24 MP. Peak Java-heap per pixel is the `int[]`
   * working copy handed to the raster (4 B) plus the filter scratch
   * (`Enhance` sharpening: 2 B of luma/blur; `BlackWhite` threshold: 1 B
   * of luma plus O(width) column sums), so ~6 B/px: 24 MP peaks near
   * 144 MB on the Java heap. Bitmap pixel memory itself is native: the
   * input (4 B/px) is released right after `getPixels` copies it out
   * (unless it is the caller's anchor), and the fresh result costs
   * another 4 B/px native. Above the cap the bitmap is downscaled before
   * filtering (still a JPEG `edited` file). An [OutOfMemoryError]
   * anywhere in the filter path — including the downscale — becomes an
   * [EditFailure], never a crash or a half-written file: the destination
   * is only opened for writing after the pixels are final.
   */
  const val MAX_FILTER_PIXELS = 24_000_000L

  data class CropRect(val x: Double, val y: Double, val width: Double, val height: Double)
  data class Applied(val width: Int, val height: Int, val bytes: Long)

  class EditFailure(message: String) : Exception(message)

  fun newEditFile(dir: File): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    return File(dir, "edit-$stamp-${((Math.random() * 0xFFFFFF).toInt()).toString(16)}.jpg")
  }

  /**
   * Applies the edit and writes a new JPEG next to the source directory.
   * [crop] and [quad] are normalized to the oriented source image; when
   * both are given the quad wins. [rotationDegrees] snaps to quarter turns;
   * [straightenDegrees] is clamped to ±[MAX_STRAIGHTEN_DEGREES].
   *
   * T4 S2 GPS: [preserveGpsFrom] is the source to copy location from when
   * GPS is on (edits keep the original's location, EXIF-only). Null (GPS
   * off, default) strips any location, as before.
   *
   * T8 S6a: [filter] transforms only the EDITED output, after every
   * geometric step; ORIGINAL (default) skips the pixel work entirely.
   */
  @Throws(EditFailure::class)
  fun apply(
    src: File,
    dest: File,
    crop: CropRect? = null,
    quad: List<EditMath.NPoint>? = null,
    rotationDegrees: Int = 0,
    straightenDegrees: Double = 0.0,
    quality: Int = DEFAULT_QUALITY,
    preserveGpsFrom: File? = null,
    filter: EditFilter = EditFilter.ORIGINAL
  ): Applied {
    if (!src.isFile || src.length() == 0L) throw EditFailure("No se encontró la foto")
    val q = quality.coerceIn(1, 100)
    val quadPoints = quad?.let {
      if (!EditMath.isValidQuad(it)) throw EditFailure("El recorte no es válido")
      EditMath.orderCorners(it)
    }
    val cropRect = crop?.let {
      val quadFromRect = EditMath.rectToQuad(it.x, it.y, it.width, it.height)
      if (!EditMath.isValidQuad(quadFromRect)) throw EditFailure("El recorte no es válido")
      quadFromRect
    }
    val active = quadPoints ?: cropRect

    val orientation = readOrientation(src)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw EditFailure("No se pudo leer la foto")
    // Work in oriented pixel space: EXIF orientations 5-8 swap the axes.
    val swapAxes = orientation in intArrayOf(5, 6, 7, 8)
    val orientedW = if (swapAxes) bounds.outHeight else bounds.outWidth
    val orientedH = if (swapAxes) bounds.outWidth else bounds.outHeight

    var sampleSize = 1
    while ((orientedW / sampleSize).toLong() * (orientedH / sampleSize) > MAX_PIXELS * 4) {
      sampleSize *= 2
    }
    val decode = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    var bitmap = BitmapFactory.decodeFile(src.absolutePath, decode)
      ?: throw EditFailure("No se pudo leer la foto")
    try {
      bitmap = bakeOrientation(bitmap, orientation)
      var working = bitmap
      if (active != null) {
        working = applyQuad(working, active)
        if (working !== bitmap) bitmap.recycle()
      }
      // Quarter-turn rotation first, then the small straightening angle.
      val steps = EditMath.rotationSteps(rotationDegrees.toDouble())
      if (steps != 0) {
        val rotated = rotateBitmap(working, steps * 90f, Color.WHITE)
        if (rotated !== working) working.recycle()
        working = rotated
      }
      val straight = EditMath.clampStraighten(straightenDegrees, MAX_STRAIGHTEN_DEGREES)
      if (straight != 0.0) {
        val fixed = rotateBitmap(working, straight.toFloat(), Color.WHITE)
        if (fixed !== working) working.recycle()
        working = fixed
      }
      // Hard cap: never emit more than 100 MP.
      val pixels = working.width.toLong() * working.height
      var out = working
      if (pixels > MAX_PIXELS) {
        val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / pixels)
        val w = (working.width * scale).roundToInt().coerceAtLeast(1)
        val h = (working.height * scale).roundToInt().coerceAtLeast(1)
        out = Bitmap.createScaledBitmap(working, w, h, true)
        if (out !== working) working.recycle()
      }
      dest.parentFile?.mkdirs()
      if (filter != EditFilter.ORIGINAL) {
        out = applyDocFilter(out, bitmap, filter)
      }
      dest.outputStream().use { stream ->
        if (!out.compress(Bitmap.CompressFormat.JPEG, q, stream)) {
          throw EditFailure("No se pudo guardar la edición")
        }
      }
      // A fresh encode carries no GPS, but strip defensively: some paths
      // preserve EXIF from the source container. With GPS on the edit
      // keeps the original's location (EXIF-only copy).
      stripLocation(dest)
      if (preserveGpsFrom != null) {
        try {
          CameraCapture.copyLocation(preserveGpsFrom, dest)
        } catch (_: Exception) {
        }
      }
      val result = Applied(out.width, out.height, dest.length())
      if (out !== bitmap) out.recycle()
      return result
    } finally {
      if (!bitmap.isRecycled) bitmap.recycle()
    }
  }

  private fun readOrientation(src: File): Int {
    return try {
      ExifInterface(src.absolutePath).getAttributeInt(
        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
      )
    } catch (_: Exception) {
      ExifInterface.ORIENTATION_NORMAL
    }
  }

  /** Bakes the EXIF orientation into the pixels; the output uses ORIENTATION_NORMAL. */
  private fun bakeOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.preRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.preRotate(90f)
        matrix.preScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.preRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.preRotate(270f)
        matrix.preScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.preRotate(270f)
      else -> return bitmap
    }
    val baked = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (baked !== bitmap) bitmap.recycle()
    return baked
  }

  /** Maps the normalized quad to an upright rectangle (perspective fix). */
  private fun applyQuad(bitmap: Bitmap, quad: List<EditMath.NPoint>): Bitmap {
    val w = bitmap.width.toFloat()
    val h = bitmap.height.toFloat()
    fun dist(a: EditMath.NPoint, b: EditMath.NPoint): Double {
      val dx = (a.x - b.x) * w
      val dy = (a.y - b.y) * h
      return kotlin.math.sqrt(dx * dx + dy * dy)
    }
    val topW = dist(quad[0], quad[1])
    val botW = dist(quad[3], quad[2])
    val leftH = dist(quad[0], quad[3])
    val rightH = dist(quad[1], quad[2])
    val outW = topW.coerceAtLeast(botW).roundToInt().coerceAtLeast(1)
    val outH = leftH.coerceAtLeast(rightH).roundToInt().coerceAtLeast(1)
    val srcPts = floatArrayOf(
      (quad[0].x * w).toFloat(), (quad[0].y * h).toFloat(),
      (quad[1].x * w).toFloat(), (quad[1].y * h).toFloat(),
      (quad[2].x * w).toFloat(), (quad[2].y * h).toFloat(),
      (quad[3].x * w).toFloat(), (quad[3].y * h).toFloat()
    )
    val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
    val matrix = Matrix()
    if (!matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
      throw EditFailure("El recorte no es válido")
    }
    // Cap the mapped size before rasterizing.
    val pixels = outW.toLong() * outH
    val (finalW, finalH) = if (pixels > MAX_PIXELS) {
      val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / pixels)
      Pair((outW * scale).roundToInt().coerceAtLeast(1), (outH * scale).roundToInt().coerceAtLeast(1))
    } else {
      Pair(outW, outH)
    }
    // Render through an oversized canvas only when shrinking: draw the full
    // quad into the target size in one pass.
    val mapped = Matrix()
    mapped.setPolyToPoly(srcPts, 0, floatArrayOf(
      0f, 0f, finalW.toFloat(), 0f, finalW.toFloat(), finalH.toFloat(), 0f, finalH.toFloat()
    ), 0, 4)
    val out = Bitmap.createBitmap(finalW, finalH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.WHITE)
    canvas.drawBitmap(bitmap, mapped, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    return out
  }

  /**
   * Filtered-output target size (T8 S6a, verification fix B1): pure size
   * math, JVM-tested in `DocFilterTargetTest`. At or below
   * [MAX_FILTER_PIXELS] the size is unchanged; above it the bitmap is
   * scaled down preserving the aspect ratio (never below 1 px per side).
   */
  fun filterTargetSize(width: Int, height: Int): Pair<Int, Int> {
    val pixels = width.toLong() * height
    if (pixels <= MAX_FILTER_PIXELS) return Pair(width, height)
    // Truncate, never round: (w*s)*(h*s) <= cap by construction, so the
    // result always fits the memory budget.
    val scale = kotlin.math.sqrt(MAX_FILTER_PIXELS.toDouble() / pixels)
    return Pair(
      (width * scale).toInt().coerceAtLeast(1),
      (height * scale).toInt().coerceAtLeast(1)
    )
  }

  /**
   * Edited-output filter (T8 S6a, verification fix B1): the filter never
   * calls `setPixels` on its input — with normal EXIF orientation the
   * input IS the immutable decoded bitmap, and mutating it throws
   * `IllegalStateException`. Instead the pixels are copied out with
   * `getPixels` (legal on immutable bitmaps), filtered in the `int[]`,
   * and returned in a fresh mutable bitmap from `Bitmap.createBitmap`,
   * so the result is always a new bitmap and the input is never written.
   * [edited] is an intermediate (never the source file); [anchor] is the
   * bitmap the `finally` block in [apply] owns and recycles, so it is
   * never recycled here even when it is also the filter input. Returns
   * the fresh bitmap to encode; every intermediate it supersedes is
   * recycled unless it is [anchor].
   */
  private fun applyDocFilter(edited: Bitmap, anchor: Bitmap, filter: EditFilter): Bitmap {
    var current = edited
    try {
      val (targetW, targetH) = filterTargetSize(current.width, current.height)
      if (targetW != current.width || targetH != current.height) {
        val smaller = Bitmap.createScaledBitmap(current, targetW, targetH, true)
        if (smaller !== current) {
          if (current !== anchor) current.recycle()
          current = smaller
        }
      }
      val w = current.width
      val h = current.height
      val argb = IntArray(w * h)
      current.getPixels(argb, 0, w, 0, 0, w, h)
      if (filter == EditFilter.ORIGINAL) return current
      // The pixels now live in `argb`: the source bitmap is no longer
      // needed. Release it before the filter allocates its scratch,
      // unless the caller still owns it ([anchor] is recycled by the
      // `finally` block in [apply]).
      if (current !== anchor) current.recycle()
      when (filter) {
        EditFilter.ENHANCED -> Enhance.apply(argb, w, h)
        EditFilter.BW -> BlackWhite.apply(argb, w, h)
        EditFilter.ORIGINAL -> throw AssertionError("unreachable")
      }
      return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    } catch (oom: OutOfMemoryError) {
      if (current !== edited && current !== anchor && !current.isRecycled) current.recycle()
      throw EditFailure("No hay memoria suficiente para aplicar el filtro")
    }
  }

  private fun rotateBitmap(bitmap: Bitmap, degrees: Float, fill: Int): Bitmap {
    val matrix = Matrix()
    matrix.preRotate(degrees)
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    // createBitmap sizes the canvas to the rotated bounds; uncovered
    // corners stay transparent — flatten onto white for JPEG.
    if (!rotated.hasAlpha()) return rotated
    val flat = Bitmap.createBitmap(rotated.width, rotated.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(flat)
    canvas.drawColor(fill)
    canvas.drawBitmap(rotated, 0f, 0f, null)
    rotated.recycle()
    return flat
  }

  /** Removes every location tag; the original pixels are never touched here. */
  fun stripLocation(file: File) {
    try {
      val exif = ExifInterface(file.absolutePath)
      exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_PROCESSING_METHOD, null)
      exif.setAttribute(ExifInterface.TAG_GPS_AREA_INFORMATION, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DOP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DEST_LATITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DEST_LONGITUDE, null)
      exif.saveAttributes()
    } catch (_: Exception) {
    }
  }
}

/**
 * Small JPEG thumbnails in the cache dir (T3). The UI shows these; full
 * images never cross the bridge.
 */
object Thumbnails {
  const val DEFAULT_MAX_DIMENSION = 512

  data class Thumb(val file: File, val width: Int, val height: Int)

  @Throws(ImageEdit.EditFailure::class)
  fun make(src: File, cacheDir: File, maxDimension: Int = DEFAULT_MAX_DIMENSION): Thumb {
    if (!src.isFile || src.length() == 0L) throw ImageEdit.EditFailure("No se encontró la foto")
    val maxDim = maxDimension.coerceIn(64, 2048)
    val dir = File(cacheDir, "thumbs").apply { mkdirs() }
    val dest = File(dir, "${src.nameWithoutExtension}-$maxDim.jpg")
    if (dest.isFile && dest.lastModified() >= src.lastModified() && dest.length() > 0) {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(dest.absolutePath, bounds)
      if (bounds.outWidth > 0 && bounds.outHeight > 0) {
        return Thumb(dest, bounds.outWidth, bounds.outHeight)
      }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      throw ImageEdit.EditFailure("No se pudo leer la foto")
    }
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    var sampleSize = 1
    while (longest / (sampleSize * 2) >= maxDim) sampleSize *= 2
    val decode = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val bitmap = BitmapFactory.decodeFile(src.absolutePath, decode)
      ?: throw ImageEdit.EditFailure("No se pudo leer la foto")
    try {
      val scale = maxDim.toDouble() / maxOf(bitmap.width, bitmap.height).toDouble()
      val w = if (scale >= 1.0) bitmap.width else (bitmap.width * scale).roundToInt().coerceAtLeast(1)
      val h = if (scale >= 1.0) bitmap.height else (bitmap.height * scale).roundToInt().coerceAtLeast(1)
      val scaled = if (w == bitmap.width && h == bitmap.height) bitmap
        else Bitmap.createScaledBitmap(bitmap, w, h, true)
      try {
        dest.outputStream().use { stream ->
          if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)) {
            throw ImageEdit.EditFailure("No se pudo generar la miniatura")
          }
        }
        return Thumb(dest, scaled.width, scaled.height)
      } finally {
        if (scaled !== bitmap) scaled.recycle()
      }
    } finally {
      bitmap.recycle()
    }
  }
}
