package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * R9d S9a/S9e orientation tests (RED): synthetic text-like pages with
 * Spanish-frequency ascenders/descenders at 0/90/180/270 must report the
 * correction that makes them upright; blank/noise/photo-like must report
 * none (rotation 0 with low confidence).
 *
 * Generator: white page, dark text lines. Each line has an x-height core
 * block plus ascender stalks above (probability ~0.35, Spanish tall
 * letters b,d,f,h,k,l,t + capitals) and descender stalks below
 * (probability ~0.12, g,j,p,q,y). Latin/Spanish printed text has clearly
 * more ascender ink than descender ink, so the ascender side is up.
 */
class PageOrientationTest {

  private fun paintUprightText(w: Int, h: Int, seed: Long = 7L): IntArray {
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val rnd = Random(seed)
    // 12 text lines across the height (margins 10% top/bottom).
    val lines = 12
    val top = (h * 0.10).toInt()
    val bottom = (h * 0.90).toInt()
    val lineH = (bottom - top) / lines
    val xh = maxOf(4, lineH * 3 / 10)
    val ascH = maxOf(2, lineH * 2 / 10)
    val descH = maxOf(2, lineH * 2 / 10)
    for (li in 0 until lines) {
      val yBase = top + li * lineH + lineH / 2
      val yCore0 = yBase - xh / 2
      val yCore1 = yBase + xh / 2
      var x = (w * 0.08).toInt()
      val xEnd = (w * 0.92).toInt()
      while (x < xEnd) {
        // Word fragment: core block width 20-60 px at work scale.
        val fragW = 20 + rnd.nextInt(40)
        val x1 = minOf(xEnd, x + fragW)
        for (y in yCore0 until yCore1) {
          if (y in 0 until h) for (xx in x until x1) px[y * w + xx] = 0xFF101010.toInt()
        }
        // Per-character stalks inside the fragment (every ~6 px,
        // Spanish frequency: ascenders (b,d,f,h,k,l,t + caps) clearly
        // outnumber descenders (g,j,p,q,y)). Stalks are 3 px wide so
        // ascender rows carry ~22 % of the core ink (above the 20 %
        // line floor, like real 800 px warps).
        var cx = x + 2
        while (cx < x1) {
          val r = rnd.nextDouble()
          if (r < 0.45) {
            // Ascender above the core.
            for (y in (yCore0 - ascH) until yCore0) {
              if (y in 0 until h) for (dx in 0..2) {
                val xx = cx + dx
                if (xx in 0 until w) px[y * w + xx] = 0xFF101010.toInt()
              }
            }
          } else if (r < 0.60) {
            // Descender below the core (rarer: Spanish g,j,p,q,y).
            for (y in yCore1 until (yCore1 + descH)) {
              if (y in 0 until h) for (dx in 0..2) {
                val xx = cx + dx
                if (xx in 0 until w) px[y * w + xx] = 0xFF101010.toInt()
              }
            }
          }
          cx += 6
        }
        x = x1 + 8 + rnd.nextInt(14)
      }
    }
    return px
  }

  private fun rotateCW(px: IntArray, w: Int, h: Int): Triple<IntArray, Int, Int> {
    // 90° clockwise: (x,y) -> (h-1-y, x); new size h x w.
    val out = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
      out[x * h + (h - 1 - y)] = px[y * w + x]
    }
    return Triple(out, h, w)
  }

  private fun rotate180(px: IntArray, w: Int, h: Int): Triple<IntArray, Int, Int> {
    val out = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
      out[(h - 1 - y) * w + (w - 1 - x)] = px[y * w + x]
    }
    return Triple(out, w, h)
  }

  private fun rotateCCW(px: IntArray, w: Int, h: Int): Triple<IntArray, Int, Int> {
    val out = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
      out[(w - 1 - x) * h + y] = px[y * w + x]
    }
    return Triple(out, h, w)
  }

  @Test
  fun `upright page needs no rotation`() {
    val w = 600
    val h = 800
    val px = paintUprightText(w, h)
    val r = PageOrientation.estimate(px, w, h)
    assertEquals("upright must stay 0, reason=${r.reason}", 0, r.rotationDegrees)
    assertTrue("confidence ${r.confidence} must clear the gate", r.confidence >= 0.25)
  }

  @Test
  fun `page photographed turned 90 deg clockwise needs 270`() {
    // Upright rotated 90 CW: text lines run bottom-to-top vertically,
    // ascenders point left. Correction 270 (90 CCW) makes it upright.
    val w = 600
    val h = 800
    val up = paintUprightText(w, h)
    val (sideways, sw, sh) = rotateCW(up, w, h)
    val r = PageOrientation.estimate(sideways, sw, sh)
    assertEquals("CW input must correct with 270, reason=${r.reason}", 270, r.rotationDegrees)
  }

  @Test
  fun `page photographed turned 90 deg counter clockwise needs 90`() {
    val w = 600
    val h = 800
    val up = paintUprightText(w, h)
    val (sideways, sw, sh) = rotateCCW(up, w, h)
    val r = PageOrientation.estimate(sideways, sw, sh)
    assertEquals("CCW input must correct with 90, reason=${r.reason}", 90, r.rotationDegrees)
  }

  @Test
  fun `upside down page needs 180`() {
    val w = 600
    val h = 800
    val up = paintUprightText(w, h)
    val (down, dw, dh) = rotate180(up, w, h)
    val r = PageOrientation.estimate(down, dw, dh)
    assertEquals("upside-down must correct with 180, reason=${r.reason}", 180, r.rotationDegrees)
  }

  @Test
  fun `blank page yields no rotation`() {
    val w = 400
    val h = 300
    val px = IntArray(w * h) { 0xFFFFFFFF.toInt() }
    val r = PageOrientation.estimate(px, w, h)
    assertEquals(0, r.rotationDegrees)
    assertTrue("blank confidence must stay below gate, got ${r.confidence}", r.confidence < 0.25)
  }

  @Test
  fun `noise yields no rotation`() {
    val w = 400
    val h = 300
    var s = 123456789L
    fun next(bound: Int): Int {
      s = (s * 1103515245 + 12345) and 0x7fffffff
      return (s % bound).toInt()
    }
    val px = IntArray(w * h) {
      val v = next(256)
      (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    val r = PageOrientation.estimate(px, w, h)
    assertEquals(0, r.rotationDegrees)
    assertTrue("noise confidence must stay below gate, got ${r.confidence}", r.confidence < 0.25)
  }

  @Test
  fun `photo-like clutter with no text lines yields no rotation`() {
    // Soft gradient + a few blobs: no line structure, no direction.
    val w = 400
    val h = 300
    val px = IntArray(w * h)
    for (y in 0 until h) for (x in 0 until w) {
      val v = (140 + 40 * x / w + 30 * y / h).toInt().coerceIn(0, 255)
      px[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
    // A dark rounded blob (a handbag, not text).
    for (y in h / 3 until 2 * h / 3) for (x in w / 3 until 2 * w / 3) {
      px[y * w + x] = 0xFF3A3A3A.toInt()
    }
    val r = PageOrientation.estimate(px, w, h)
    assertEquals(0, r.rotationDegrees)
  }
}
