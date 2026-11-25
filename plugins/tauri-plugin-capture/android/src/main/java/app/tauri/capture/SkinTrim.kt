package app.tauri.capture

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Skin trim after the warp (R9d S9d): on the warped page, skin-tone
 * pixels (reusing [EdgeRefine.isSkinPixel]) touching a border trim that
 * side inward until the band is clear, at most [SKIN_MAX_FRACTION] per
 * side and only that side. The result folds into the quad like the
 * existing dark trim.
 *
 * Two passes avoid corner pollution (like [AutoCorrect.estimateTrim]):
 * left/right scan the full height first, then top/bottom scan the
 * interior width left after the horizontal trims. A side trims only
 * when its outermost 1 % slice carries skin ([SKIN_DETECT_FRACTION]);
 * it stops at the first slice below [SKIN_CLEAR_FRACTION]. When the
 * central paper itself carries skin ([CENTRAL_SKIN_MAX]) the paper tone
 * is unreliable and nothing trims.
 *
 * The [ignoreLeft]/[ignoreTop]/[ignoreRight]/[ignoreBottom] fractions
 * are the dark trim already taken: the scan starts past them (a table
 * band outside a thumb must not hide the thumb), and the returned
 * fractions are additional to them, still capped at 6 % each.
 */
object SkinTrim {
  /** Maximum skin trim per side (fraction of the warped image). */
  const val SKIN_MAX_FRACTION = 0.06

  /** Outermost 1 % slice must carry this much skin to trim the side. */
  const val SKIN_DETECT_FRACTION = 0.02

  /** A 1 % slice below this much skin is clear: the trim stops. */
  const val SKIN_CLEAR_FRACTION = 0.01

  /** Central paper above this skin fraction disables the trim. */
  const val CENTRAL_SKIN_MAX = 0.01

  /** Central window for the paper-tone check (borders excluded). */
  const val BORDER_EXCLUDE_FRACTION = 0.15

  fun estimate(pixels: IntArray, w: Int, h: Int): AutoCorrect.CropFractions =
    estimate(pixels, w, h, 0.0, 0.0, 0.0, 0.0)

  fun estimate(
    pixels: IntArray,
    w: Int,
    h: Int,
    ignoreLeft: Double,
    ignoreTop: Double,
    ignoreRight: Double,
    ignoreBottom: Double
  ): AutoCorrect.CropFractions {
    if (w < 40 || h < 40 || pixels.size < w * h) return AutoCorrect.CropFractions.ZERO
    try {
      val n = w * h
      val skin = BooleanArray(n)
      for (i in 0 until n) {
        if (i % 262144 == 0 && interrupted()) return AutoCorrect.CropFractions.ZERO
        val c = pixels[i]
        skin[i] = EdgeRefine.isSkinPixel((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
      }
      // Paper-tone guard: warm paper must not read as a thumb.
      val bx = (w * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, w / 2)
      val by = (h * BORDER_EXCLUDE_FRACTION).roundToInt().coerceIn(0, h / 2)
      var centralSkin = 0L
      var centralN = 0L
      for (y in by until (h - by)) {
        for (x in bx until (w - bx)) {
          if (skin[y * w + x]) centralSkin++
          centralN++
        }
      }
      if (centralN > 0 && centralSkin.toDouble() / centralN > CENTRAL_SKIN_MAX) {
        return AutoCorrect.CropFractions.ZERO
      }
      fun sliceSkinFrac(x0: Int, y0: Int, x1: Int, y1: Int): Double {
        val cx0 = x0.coerceIn(0, w)
        val cx1 = x1.coerceIn(0, w)
        val cy0 = y0.coerceIn(0, h)
        val cy1 = y1.coerceIn(0, h)
        if (cx1 <= cx0 || cy1 <= cy0) return 0.0
        var s = 0L
        var count = 0L
        var y = cy0
        while (y < cy1) {
          var x = cx0
          while (x < cx1) {
            if (skin[y * w + x]) s++
            count++
            x += 2
          }
          y += 2
        }
        if (count == 0L) return 0.0
        return s.toDouble() / count
      }
      val steps = (SKIN_MAX_FRACTION * 100).roundToInt()
      fun scanSide(side: Int, fixed0: Int, fixed1: Int, fromStart: Int, horizontal: Boolean): Double {
        // side: 0 left, 1 top, 2 right, 3 bottom. [fromStart] is the
        // ignore edge in px; each step is 1 % of the full dimension.
        val dim = if (horizontal) w else h
        for (k in 1..steps) {
          if (interrupted()) return (k - 1) / 100.0
          val f0: Int
          val f1: Int
          when (side) {
            0 -> {
              f0 = fromStart + (k - 1) * w / 100
              f1 = fromStart + k * w / 100
              val frac = sliceSkinFrac(f0, fixed0, f1, fixed1)
              if (k == 1 && frac < SKIN_DETECT_FRACTION) return 0.0
              if (frac < SKIN_CLEAR_FRACTION) return (k - 1) / 100.0
            }
            2 -> {
              f0 = (w - fromStart) - k * w / 100
              f1 = (w - fromStart) - (k - 1) * w / 100
              val frac = sliceSkinFrac(f0, fixed0, f1, fixed1)
              if (k == 1 && frac < SKIN_DETECT_FRACTION) return 0.0
              if (frac < SKIN_CLEAR_FRACTION) return (k - 1) / 100.0
            }
            1 -> {
              f0 = fromStart + (k - 1) * h / 100
              f1 = fromStart + k * h / 100
              val frac = sliceSkinFrac(fixed0, f0, fixed1, f1)
              if (k == 1 && frac < SKIN_DETECT_FRACTION) return 0.0
              if (frac < SKIN_CLEAR_FRACTION) return (k - 1) / 100.0
            }
            else -> {
              f0 = (h - fromStart) - k * h / 100
              f1 = (h - fromStart) - (k - 1) * h / 100
              val frac = sliceSkinFrac(fixed0, f0, fixed1, f1)
              if (k == 1 && frac < SKIN_DETECT_FRACTION) return 0.0
              if (frac < SKIN_CLEAR_FRACTION) return (k - 1) / 100.0
            }
          }
          if (dim <= 0) return 0.0
        }
        return SKIN_MAX_FRACTION
      }
      val il = (ignoreLeft.coerceIn(0.0, 0.4) * w).roundToInt().coerceIn(0, w)
      val ir = (ignoreRight.coerceIn(0.0, 0.4) * w).roundToInt().coerceIn(0, w)
      val it = (ignoreTop.coerceIn(0.0, 0.4) * h).roundToInt().coerceIn(0, h)
      val ib = (ignoreBottom.coerceIn(0.0, 0.4) * h).roundToInt().coerceIn(0, h)
      val left = scanSide(0, 0, h, il, true)
      val right = scanSide(2, 0, h, ir, true)
      val lx = (left * w).roundToInt() + il
      val rx = w - (right * w).roundToInt() - ir
      val top = scanSide(1, lx, max(lx, rx), it, false)
      val bottom = scanSide(3, lx, max(lx, rx), ib, false)
      return AutoCorrect.CropFractions(left = left, top = top, right = right, bottom = bottom)
    } catch (_: Exception) {
      return AutoCorrect.CropFractions.ZERO
    }
  }

  private fun interrupted(): Boolean = Thread.currentThread().isInterrupted
}
