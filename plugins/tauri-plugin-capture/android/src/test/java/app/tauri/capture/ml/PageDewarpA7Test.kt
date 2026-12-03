package app.tauri.capture.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * T30-B S5 RED: pure A7 steps (quad expansion, paper colour, mask,
 * rectangle rule, grid upsampling) against the golden values computed
 * by `scripts/t30/a7_parity.py` on a synthetic page (no user photos).
 */
class PageDewarpA7Test {

  private fun loadParity(): Map<String, Any?> {
    val text = javaClass.getResource("/a7parity.json")!!.readText()
    return parseJsonObject(text)
  }

  // Minimal JSON reader (the fixture is a flat object of numbers/arrays).
  private fun parseJsonObject(text: String): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    var i = text.indexOf('{') + 1
    while (true) {
      i = text.indexOf('"', i)
      if (i < 0) break
      val end = text.indexOf('"', i + 1)
      val key = text.substring(i + 1, end)
      var j = text.indexOf(':', end) + 1
      while (text[j].isWhitespace()) j++
      if (text[j] == 'n') {
        out[key] = null
        i = j + 4
      } else if (text[j] == '[') {
        var depth = 0
        var k = j
        while (true) {
          if (text[k] == '[') depth++
          if (text[k] == ']') depth--
          k++
          if (depth == 0) break
        }
        out[key] = text.substring(j, k)
        i = k
      } else {
        var k = j
        while (k < text.length && text[k] != ',' && text[k] != '}') k++
        out[key] = text.substring(j, k).trim().toDouble()
        i = k
      }
      val comma = text.indexOf(',', i)
      val brace = text.indexOf('}', i)
      if (brace >= 0 && (comma < 0 || brace < comma)) break
      i = comma + 1
    }
    return out
  }

  private fun doubles(raw: String): List<Double> =
    raw.replace("[", "").replace("]", "").split(",")
      .map { it.trim() }.filter { it.isNotEmpty() }.map { it.toDouble() }

  @Test
  fun `expandQuadNoClamp matches margin2_run`() {
    val p = loadParity()
    val quad = doubleArrayOf(20.0, 10.0, 185.0, 25.0, 178.0, 132.0, 12.0, 118.0)
    val expanded = PageDewarpA7.expandQuadNoClamp(quad, 0.10)
    // Full-precision reference (the script's info dict rounds to 1dp).
    assertEquals(198.01623442529808, expanded.diag, 1e-12)
    assertEquals(19.80162344252981, expanded.pushPx, 1e-12)
    val want = doubles(p["expand_quad"] as String)
    for (i in want.indices) {
      assertTrue(
        "coord $i: ${expanded.points[i]} vs ${want[i]}",
        abs(expanded.points[i] - want[i]) < 2e-6
      )
    }
  }

  @Test
  fun `expansion pushes outward from centroid`() {
    val quad = doubleArrayOf(20.0, 10.0, 185.0, 25.0, 178.0, 132.0, 12.0, 118.0)
    val expanded = PageDewarpA7.expandQuadNoClamp(quad, 0.10)
    val cx = quad.filterIndexed { i, _ -> i % 2 == 0 }.average()
    val cy = quad.filterIndexed { i, _ -> i % 2 == 1 }.average()
    for (i in 0 until 4) {
      val before = kotlin.math.hypot(quad[i * 2] - cx, quad[i * 2 + 1] - cy)
      val after = kotlin.math.hypot(expanded.points[i * 2] - cx, expanded.points[i * 2 + 1] - cy)
      assertTrue("corner $i must move outward", after > before)
    }
  }

  @Test
  fun `paperColorRing matches paper_color median`() {
    val p = loadParity()
    // 120x90 synthetic page: paper (202,191,178) with a 1px desk border.
    val w = 120
    val h = 90
    val paper = (0xFF shl 24) or (178 shl 16) or (191 shl 8) or 202
    val desk = (0xFF shl 24) or (45 shl 16) or (42 shl 8) or 40
    val argb = IntArray(w * h) { paper }
    for (x in 0 until w) {
      argb[x] = desk
      argb[(h - 1) * w + x] = desk
    }
    for (y in 0 until h) {
      argb[y * w] = desk
      argb[y * w + w - 1] = desk
    }
    // BGR order like the reference.
    assertArrayEquals(intArrayOf(202, 191, 178), PageDewarpA7.paperColorRing(argb, w, h))
    val want = doubles(p["paper_bgr"] as String).map { it.toInt() }
    assertEquals(listOf(202, 191, 178), want)
  }

  @Test
  fun `outputMask and axisCrop match final2_run`() {
    val p = loadParity()
    val ww = 120
    val hh = 90
    val w0 = 96
    val h0 = 72
    val px = (ww - w0) / 2
    val py = (hh - h0) / 2
    // Same synthetic bowed map as a7_parity.py.
    val fmap = DoubleArray(ww * hh * 2)
    for (y in 0 until hh) {
      for (x in 0 until ww) {
        val sx = (px - 2) + (x + 0.5) / ww * (w0 + 4) +
          3 * kotlin.math.sin(Math.PI * (y + 0.5) / hh)
        val sy = (py - 2) + (y + 0.5) / hh * (h0 + 4)
        fmap[(y * ww + x) * 2] = (sx + 0.5) / ww * 2 - 1
        fmap[(y * ww + x) * 2 + 1] = (sy + 0.5) / hh * 2 - 1
      }
    }
    val rect = doubleArrayOf(px.toDouble(), py.toDouble(), (px + w0).toDouble(), (py + h0).toDouble())
    val mask = PageDewarpA7.outputMask(fmap, ww, hh, rect)
    val frac = mask.count { it }.toDouble() / mask.size
    assertTrue("mask frac $frac vs 0.913704", abs(frac - 0.913704) < 2e-6)
    val box = PageDewarpA7.axisCrop(mask, ww, hh, 0.90)
    assertNotNull(box!!)
    assertArrayEquals(intArrayOf(2, 2, 114, 88), box)
    // tau=0.97 has no qualifying line on this fixture: skip the flatten.
    assertNull(PageDewarpA7.axisCrop(mask, ww, hh, 0.97))
  }

  @Test
  fun `axisCrop on empty mask skips`() {
    assertNull(PageDewarpA7.axisCrop(BooleanArray(20 * 10), 20, 10, 0.90))
  }

  @Test
  fun `validCropBox rejects slivers`() {
    // Full frame is fine; a 1px sliver or an out-of-frame box is not.
    assertTrue(PageDewarpA7.validCropBox(intArrayOf(2, 2, 114, 88), 120, 90))
    assertTrue(!PageDewarpA7.validCropBox(intArrayOf(0, 0, 120, 1), 120, 90))
    assertTrue(!PageDewarpA7.validCropBox(intArrayOf(0, 0, 10, 90), 120, 90))
    assertTrue(!PageDewarpA7.validCropBox(intArrayOf(-4, 0, 120, 90), 120, 90))
  }

  @Test
  fun `upsampleGridBilinear matches cv2 INTER_LINEAR`() {
    val p = loadParity()
    val gw = 4
    val gh = 3
    val gridIn = doubles(p["grid_in"] as String).toDoubleArray()
    val up = PageDewarpA7.upsampleGridBilinear(gridIn, gw, gh, 8, 6)
    val want = doubles(p["grid_up_8x6"] as String).toDoubleArray()
    assertEquals(want.size, up.size)
    for (i in want.indices) {
      assertTrue("grid $i: ${up[i]} vs ${want[i]}", abs(up[i] - want[i]) < 2e-6)
    }
  }

  @Test
  fun `remapBilinear identity grid restores pixels`() {
    val w = 8
    val h = 6
    val src = IntArray(w * h) { i -> (0xFF shl 24) or ((i * 5 % 256) shl 16) or ((i * 11 % 256) shl 8) or (i * 17 % 256) }
    val fmap = DoubleArray(w * h * 2)
    for (y in 0 until h) {
      for (x in 0 until w) {
        fmap[(y * w + x) * 2] = (x + 0.5) / w * 2 - 1
        fmap[(y * w + x) * 2 + 1] = (y + 0.5) / h * 2 - 1
      }
    }
    val mapPx = PageDewarpA7.gridToPixels(fmap, w, h)
    val out = PageDewarpA7.remapBilinear(src, w, h, mapPx)
    assertArrayEquals(src, out)
  }

  @Test
  fun `workingSize caps pixels keeping the aspect`() {
    assertEquals(Pair(100, 50), PageDewarpA7.workingSize(100, 50))
    val (w, h) = PageDewarpA7.workingSize(4000, 3000)
    assertTrue(w.toLong() * h <= PageDewarpA7.WORKING_MAX_PIXELS)
    assertEquals(4.0 / 3.0, w.toDouble() / h, 0.01)
  }

  @Test
  fun `flattenPage with a constant grid keeps the full frame`() {
    // A grid sampling the page center everywhere: the whole padded
    // frame is inside the mask, so the tau crop keeps everything.
    // Exercises the full orchestration (pad -> infer -> upsample ->
    // remap -> mask -> crop) deterministically.
    val w0 = 96
    val h0 = 72
    val paper = (0xFF shl 24) or (178 shl 16) or (191 shl 8) or 202
    val page = IntArray(w0 * h0) { paper }
    val infer = PageDewarpA7.GridInfer { argb, w, h ->
      val px = (PageDewarpA7.MARGIN_FRAC * w0).roundToInt()
      val py = (PageDewarpA7.MARGIN_FRAC * h0).roundToInt()
      val ww = (w0 + 2 * px).toDouble()
      val hh = (h0 + 2 * py).toDouble()
      val cx = (px + w0 / 2.0 + 0.5) / ww * 2 - 1
      val cy = (py + h0 / 2.0 + 0.5) / hh * 2 - 1
      val grid = DoubleArray(PageDewarpA7.GRID_GW * PageDewarpA7.GRID_GH * 2)
      for (i in grid.indices step 2) {
        grid[i] = cx
        grid[i + 1] = cy
      }
      PageDewarpA7.GridSample(grid, PageDewarpA7.GRID_GW, PageDewarpA7.GRID_GH, 3L)
    }
    val flat = PageDewarpA7.flattenPage(page, w0, h0, infer)
    assertNotNull(flat!!)
    // 10 % pad on 96x72 -> 116x86, fully kept.
    assertEquals(intArrayOf(0, 0, 116, 86).toList(), flat.box.toList())
    assertEquals(116, flat.w)
    assertEquals(86, flat.h)
    assertEquals(3L, flat.inferMs)
    assertEquals(1.0, flat.maskFrac, 1e-9)
    // BGR of the uniform test page (ARGB 178,191,202).
    assertEquals(listOf(202, 191, 178), flat.paperBgr.toList())
  }

  @Test
  fun `flattenPage returns null when inference fails`() {
    val page = IntArray(32 * 24) { -1 }
    val flat = PageDewarpA7.flattenPage(page, 32, 24, PageDewarpA7.GridInfer { _, _, _ -> null })
    assertNull(flat)
  }

  @Test
  fun `flattenPage returns null on garbage input`() {
    val infer = PageDewarpA7.GridInfer { _, _, _ -> null }
    assertNull(PageDewarpA7.flattenPage(IntArray(0), 0, 0, infer))
  }
}
