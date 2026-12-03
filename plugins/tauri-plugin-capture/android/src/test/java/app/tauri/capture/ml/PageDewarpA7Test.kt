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
  fun `upsampleGridBilinear matches the graph align_corners Resize`() {
    // JD-A-005: the pinned grid graph upsamples with
    // coordinate_transformation_mode=align_corners (golden from an ORT
    // Resize node in a7_parity.py), not half-pixel centers.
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
    // Corners map exactly onto the grid corners (align_corners).
    assertEquals(gridIn[0], up[0], 1e-12)
    assertEquals(gridIn[(gh * gw - 1) * 2 + 1], up[(6 * 8 - 1) * 2 + 1], 1e-12)
  }

  @Test
  fun `remapBilinear identity grid restores pixels`() {
    // GridSample align_corners=1: g = -1 / +1 are the first / last pixel centers.
    val w = 8
    val h = 6
    val src = IntArray(w * h) { i -> (0xFF shl 24) or ((i * 5 % 256) shl 16) or ((i * 11 % 256) shl 8) or (i * 17 % 256) }
    val fmap = DoubleArray(w * h * 2)
    for (y in 0 until h) {
      for (x in 0 until w) {
        fmap[(y * w + x) * 2] = x.toDouble() / (w - 1) * 2 - 1
        fmap[(y * w + x) * 2 + 1] = y.toDouble() / (h - 1) * 2 - 1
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
  fun `sourceWorkingSize caps the PADDED frame`() {
    // JD-A-007/JD-B-001: the cap budgets the 1.44x padded frame, not the input.
    for ((sw, sh) in listOf(4000 to 3000, 12000 to 9000, 3000 to 4000, 20000 to 900, 900 to 20000, 2048 to 1536)) {
      val (w, h) = PageDewarpA7.sourceWorkingSize(sw, sh)
      assertTrue("$sw x $sh -> $w x $h upscaled", w <= sw && h <= sh)
      val (pw, ph) = PageDewarpA7.paddedSize(w, h)
      assertTrue("$sw x $sh -> padded $pw x $ph", pw.toLong() * ph <= PageDewarpA7.WORKING_MAX_PIXELS)
      assertEquals(sw.toDouble() / sh, w.toDouble() / h, 0.02 * sw / sh)
    }
    // Small pages pass through untouched.
    assertEquals(Pair(1200, 900), PageDewarpA7.sourceWorkingSize(1200, 900))
  }

  @Test
  fun `peak heap at the working cap stays well under 120 MB`() {
    // JD-A-007/JD-B-001 allocation budget (Java heap; bitmaps and ORT
    // tensors live in native memory). Worst cases: a 108 MP frame and
    // a 12 MP frame decoded at the bounded working size, an extreme
    // strip, and a caller that hands an undecimated 12 MP array.
    val cases = listOf(12000 to 9000, 4000 to 3000, 3000 to 4000, 20000 to 900)
    for ((sw, sh) in cases) {
      val (w, h) = PageDewarpA7.sourceWorkingSize(sw, sh)
      val peak = PageDewarpA7.peakHeapBytes(w, h)
      println("PageDewarpA7 budget: $sw x $sh decoded $w x $h peak=${peak / 1_000_000} MB")
      assertTrue("peak $peak for $sw x $sh", peak <= 90_000_000L)
    }
    val raw = PageDewarpA7.peakHeapBytes(4000, 3000)
    println("PageDewarpA7 budget: undecimated 4000 x 3000 peak=${raw / 1_000_000} MB")
    assertTrue("undecimated peak $raw", raw <= 120_000_000L)
  }

  /** Align-corners grid sampling a [w0]x[h0] page with [over] px overscan. */
  private fun pageGrid(w0: Int, h0: Int, bow: Double = 0.0, over: Double = 2.0): PageDewarpA7.GridInfer {
    return PageDewarpA7.GridInfer { _, _, _ ->
      val px = (PageDewarpA7.MARGIN_FRAC * w0).roundToInt()
      val py = (PageDewarpA7.MARGIN_FRAC * h0).roundToInt()
      val ww = (w0 + 2 * px).toDouble()
      val hh = (h0 + 2 * py).toDouble()
      val gw = PageDewarpA7.GRID_GW
      val gh = PageDewarpA7.GRID_GH
      val grid = DoubleArray(gw * gh * 2)
      for (j in 0 until gh) {
        for (i in 0 until gw) {
          val u = i.toDouble() / (gw - 1)
          val v = j.toDouble() / (gh - 1)
          val sx = px - over + u * (w0 + 2 * over) + bow * kotlin.math.sin(Math.PI * v)
          val sy = py - over + v * (h0 + 2 * over)
          grid[(j * gw + i) * 2] = sx / (ww - 1) * 2 - 1
          grid[(j * gw + i) * 2 + 1] = sy / (hh - 1) * 2 - 1
        }
      }
      PageDewarpA7.GridSample(grid, gw, gh, 3L)
    }
  }

  @Test
  fun `flattenPage spreading the page keeps nearly the full frame`() {
    val w0 = 96
    val h0 = 72
    val paper = (0xFF shl 24) or (178 shl 16) or (191 shl 8) or 202
    val page = IntArray(w0 * h0) { paper }
    val flat = PageDewarpA7.flattenPage(page, w0, h0, pageGrid(w0, h0))
    assertNotNull(flat!!)
    assertTrue("box ${flat.box.toList()}", flat.w >= 100 && flat.h >= 75)
    assertEquals(3L, flat.inferMs)
    assertTrue("maskFrac ${flat.maskFrac}", flat.maskFrac > 0.85)
    assertEquals(listOf(202, 191, 178), flat.paperBgr.toList())
  }

  @Test
  fun `streaming flatten equals the dense reference pipeline`() {
    // The memory-bounded orchestration must produce exactly the dense
    // upsample -> remap -> mask -> tau crop result.
    val w0 = 90
    val h0 = 70
    val page = IntArray(w0 * h0) { i ->
      val x = i % w0
      val y = i / w0
      (0xFF shl 24) or ((x * 3 % 256) shl 16) or ((y * 7 % 256) shl 8) or ((x + y) % 256)
    }
    val infer = pageGrid(w0, h0, bow = 3.0)
    val flat = PageDewarpA7.flattenPage(page, w0, h0, infer)
    assertNotNull(flat!!)
    val px = (PageDewarpA7.MARGIN_FRAC * w0).roundToInt()
    val py = (PageDewarpA7.MARGIN_FRAC * h0).roundToInt()
    val pw = w0 + 2 * px
    val ph = h0 + 2 * py
    val padded = IntArray(pw * ph) { (0xFF shl 24) or (flat.paperBgr[2] shl 16) or (flat.paperBgr[1] shl 8) or flat.paperBgr[0] }
    for (y in 0 until h0) System.arraycopy(page, y * w0, padded, (y + py) * pw + px, w0)
    val s = infer.infer(padded, pw, ph)!!
    val fmap = PageDewarpA7.upsampleGridBilinear(s.grid, s.gw, s.gh, pw, ph)
    val dew = PageDewarpA7.remapBilinear(padded, pw, ph, PageDewarpA7.gridToPixels(fmap, pw, ph))
    val mask = PageDewarpA7.outputMask(
      fmap, pw, ph,
      doubleArrayOf(px.toDouble(), py.toDouble(), (px + w0).toDouble(), (py + h0).toDouble())
    )
    val box = PageDewarpA7.axisCrop(mask, pw, ph)!!
    assertArrayEquals(box, flat.box)
    assertEquals(mask.count { it }.toDouble() / mask.size, flat.maskFrac, 1e-12)
    val bw = box[2] - box[0]
    for (y in 0 until box[3] - box[1]) {
      for (x in 0 until bw) {
        assertEquals("px $x,$y", dew[(box[1] + y) * pw + box[0] + x], flat.pixels[y * bw + x])
      }
    }
  }

  @Test
  fun `flattenPage downscales an oversized input under the padded cap`() {
    val w0 = 400
    val h0 = 300
    val page = IntArray(w0 * h0) { (0xFF shl 24) or 0xC8C8C8 }
    val cap = 60_000L
    val (sw, sh) = PageDewarpA7.sourceWorkingSize(w0, h0, cap)
    var seen = 0L
    val grid = pageGrid(sw, sh)
    val flat = PageDewarpA7.flattenPage(page, w0, h0, PageDewarpA7.GridInfer { a, w, h ->
      seen = w.toLong() * h
      grid.infer(a, w, h)
    }, cap)
    assertNotNull(flat!!)
    assertTrue("model saw $seen px", seen <= cap)
    assertTrue("out ${flat.w} x ${flat.h}", flat.w.toLong() * flat.h <= cap)
  }

  @Test
  fun `flattenPage with a collapsed grid keeps the readable page`() {
    // JD-A-010: a grid sampling the page center everywhere passes the
    // output-box checks (full frame, maskFrac 1) but samples a single
    // colour; the source-coverage guard must skip it.
    val w0 = 96
    val h0 = 72
    val page = IntArray(w0 * h0) { i -> (0xFF shl 24) or ((i % 251) shl 8) }
    val infer = PageDewarpA7.GridInfer { _, _, _ ->
      val px = (PageDewarpA7.MARGIN_FRAC * w0).roundToInt()
      val py = (PageDewarpA7.MARGIN_FRAC * h0).roundToInt()
      val ww = (w0 + 2 * px).toDouble()
      val hh = (h0 + 2 * py).toDouble()
      val cx = (px + w0 / 2.0) / (ww - 1) * 2 - 1
      val cy = (py + h0 / 2.0) / (hh - 1) * 2 - 1
      val grid = DoubleArray(PageDewarpA7.GRID_GW * PageDewarpA7.GRID_GH * 2)
      for (i in grid.indices step 2) {
        grid[i] = cx
        grid[i + 1] = cy
      }
      PageDewarpA7.GridSample(grid, PageDewarpA7.GRID_GW, PageDewarpA7.GRID_GH, 3L)
    }
    assertNull(PageDewarpA7.flattenPage(page, w0, h0, infer))
  }

  @Test
  fun `flattenPage with a grid folded onto one strip skips`() {
    // JD-A-010: sources squeezed into a thin central band cover a
    // sliver of the page; the flatten must be skipped.
    val w0 = 96
    val h0 = 72
    val page = IntArray(w0 * h0) { (0xFF shl 24) or 0x808080 }
    val infer = PageDewarpA7.GridInfer { _, _, _ ->
      val px = (PageDewarpA7.MARGIN_FRAC * w0).roundToInt()
      val py = (PageDewarpA7.MARGIN_FRAC * h0).roundToInt()
      val ww = (w0 + 2 * px).toDouble()
      val hh = (h0 + 2 * py).toDouble()
      val gw = PageDewarpA7.GRID_GW
      val gh = PageDewarpA7.GRID_GH
      val grid = DoubleArray(gw * gh * 2)
      for (j in 0 until gh) {
        for (i in 0 until gw) {
          val sx = px + w0 * (0.45 + 0.1 * i / (gw - 1))
          val sy = py + h0 * (0.45 + 0.1 * j / (gh - 1))
          grid[(j * gw + i) * 2] = sx / (ww - 1) * 2 - 1
          grid[(j * gw + i) * 2 + 1] = sy / (hh - 1) * 2 - 1
        }
      }
      PageDewarpA7.GridSample(grid, gw, gh, 3L)
    }
    assertNull(PageDewarpA7.flattenPage(page, w0, h0, infer))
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
