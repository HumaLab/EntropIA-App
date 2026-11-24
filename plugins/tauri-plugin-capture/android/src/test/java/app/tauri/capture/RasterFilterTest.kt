package app.tauri.capture

import app.tauri.capture.raster.BlackWhite
import app.tauri.capture.raster.Enhance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T8 S6a JVM tests for the MakeACopy raster filters on small synthetic
 * images (white paper + dark text). The filters run on plain `int[]`
 * pixels, so no Android bitmap is needed here.
 */
class RasterFilterTest {

  /** White paper with a soft shadow gradient and dark text bars. */
  private fun paperWithText(w: Int = 160, h: Int = 120): IntArray {
    val out = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        // Paper base 205..235 left-to-right (shadow on the left).
        var luma = 205 + (30 * x / w)
        // A darker text bar every 20 rows, columns 20..w-20.
        val inTextRow = (y % 20) in 8..11
        if (inTextRow && x in 20 until w - 20) luma = 40
        out[y * w + x] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
      }
    }
    return out
  }

  private fun channelMeans(argb: IntArray): Triple<Double, Double, Double> {
    var r = 0L
    var g = 0L
    var b = 0L
    for (p in argb) {
      r += (p shr 16) and 0xFF
      g += (p shr 8) and 0xFF
      b += p and 0xFF
    }
    val n = argb.size.toDouble()
    return Triple(r / n, g / n, b / n)
  }

  @Test
  fun `enhance lifts the paper background near white`() {
    val w = 160
    val h = 120
    val argb = paperWithText(w, h)
    Enhance.apply(argb, w, h)
    // Background pixel far from any text (top-left corner area is row 0..7,
    // above the first text bar).
    val corner = argb[2 * w + 150]
    val r = (corner shr 16) and 0xFF
    val g = (corner shr 8) and 0xFF
    val b = corner and 0xFF
    assertTrue("paper should lift near white, got $r,$g,$b", r >= 250 && g >= 250 && b >= 250)
  }

  @Test
  fun `enhance keeps the ink dark`() {
    val w = 160
    val h = 120
    val argb = paperWithText(w, h)
    Enhance.apply(argb, w, h)
    // Middle of a text bar (row 10 is inside the 8..11 band).
    var sum = 0L
    var n = 0
    for (x in 30 until w - 30) {
      val p = argb[10 * w + x]
      sum += ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)
      n += 3
    }
    val mean = sum.toDouble() / n
    assertTrue("ink should stay dark, got mean $mean", mean < 110)
  }

  @Test
  fun `enhance is deterministic across runs`() {
    val w = 160
    val h = 120
    val first = paperWithText(w, h)
    val second = first.clone()
    Enhance.apply(first, w, h)
    Enhance.apply(second, w, h)
    assertTrue("parallel filter must be deterministic", first.contentEquals(second))
  }

  @Test
  fun `blackwhite yields only pure black or white`() {
    val w = 160
    val h = 120
    val argb = paperWithText(w, h)
    BlackWhite.apply(argb, w, h)
    val white = 0xFFFFFFFF.toInt()
    val black = 0xFF000000.toInt()
    for (p in argb) {
      assertTrue(
        "every pixel must be pure black or white, got ${Integer.toHexString(p)}",
        p == white || p == black
      )
    }
  }

  @Test
  fun `blackwhite keeps paper white and ink black`() {
    val w = 160
    val h = 120
    val argb = paperWithText(w, h)
    BlackWhite.apply(argb, w, h)
    val white = 0xFFFFFFFF.toInt()
    val black = 0xFF000000.toInt()
    // Background corner stays white.
    assertEquals(white, argb[2 * w + 150])
    // Text bars turn black (row 10 is inside a text band).
    var blackCount = 0
    for (x in 30 until w - 30) {
      if (argb[10 * w + x] == black) blackCount++
    }
    assertTrue("text should binarize to black, got $blackCount black", blackCount > (w - 60) / 2)
  }

  @Test
  fun `blackwhite is deterministic across runs`() {
    val w = 160
    val h = 120
    val first = paperWithText(w, h)
    val second = first.clone()
    BlackWhite.apply(first, w, h)
    BlackWhite.apply(second, w, h)
    assertTrue("parallel threshold must be deterministic", first.contentEquals(second))
  }

  @Test
  fun `flatten without sharpen keeps array size and alpha`() {
    val w = 64
    val h = 48
    val argb = paperWithText(w, h)
    Enhance.flatten(argb, w, h)
    assertEquals(w * h, argb.size)
    for (p in argb) {
      assertEquals("alpha must stay opaque", 0xFF, (p ushr 24))
    }
  }
}
