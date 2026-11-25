package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * R9c S9b JVM tests for the gradient edge refinement [EdgeRefine].
 *
 * After [PaperRegion]'s coarse quad, each side is re-fit at ~1600 px
 * from gradient-magnitude edge points along the side normal (±3 % band),
 * keeping points whose paper side is bright/low-chroma while the outside
 * is not skin, RANSAC-fitting a line per side and intersecting the lines.
 * The refinement wins only when it improves the edge-support score and
 * stays within 4 % of the coarse quad; a hand occluding an edge must be
 * extrapolated from the clean part of that side (the thumb is excluded).
 *
 * Synthetic scenes only (no Bitmap/EXIF/Android): a bright trapezoid page
 * on a dark desk, an optional skin-colored thumb blob over the left edge.
 */
class EdgeRefineTest {

  private fun paintScene(
    w: Int,
    h: Int,
    page: List<EditMath.NPoint>,
    bg: Int = (0xFF shl 24) or (40 shl 16) or (45 shl 8) or 60,
    fg: Int = (0xFF shl 24) or (245 shl 16) or (243 shl 8) or 238
  ): IntArray {
    val px = IntArray(w * h) { bg }
    for (y in 0 until h) {
      for (x in 0 until w) {
        val nx = x.toDouble() / (w - 1)
        val ny = y.toDouble() / (h - 1)
        var sign = 0
        var inside = true
        for (i in 0 until 4) {
          val a = page[i]
          val b = page[(i + 1) % 4]
          val cross = (b.x - a.x) * (ny - a.y) - (b.y - a.y) * (nx - a.x)
          val s = when {
            cross > 1e-9 -> 1
            cross < -1e-9 -> -1
            else -> 0
          }
          if (s != 0) {
            if (sign == 0) sign = s
            else if (sign != s) {
              inside = false
              break
            }
          }
        }
        if (inside) px[y * w + x] = fg
      }
    }
    return px
  }

  /** Skin-colored thumb blob straddling the page edge (field tones). */
  private fun paintThumb(
    px: IntArray,
    w: Int,
    h: Int,
    cx: Double,
    cy: Double,
    rx: Double,
    ry: Double,
    color: Int = (0xFF shl 24) or (184 shl 16) or (128 shl 8) or 105
  ) {
    for (y in 0 until h) {
      for (x in 0 until w) {
        val dx = (x - cx) / rx
        val dy = (y - cy) / ry
        if (dx * dx + dy * dy <= 1.0) px[y * w + x] = color
      }
    }
  }

  private fun loosen(
    quad: List<EditMath.NPoint>,
    frac: Double,
    extraLeft: Double = 0.0
  ): List<EditMath.NPoint> {
    val cx = quad.sumOf { it.x } / 4.0
    val cy = quad.sumOf { it.y } / 4.0
    return quad.mapIndexed { i, p ->
      val f = frac + (if (i == 0 || i == 3) extraLeft else 0.0)
      EditMath.NPoint(cx + (p.x - cx) * (1 + f), cy + (p.y - cy) * (1 + f))
    }
  }

  private fun edgeMapOf(px: IntArray, w: Int, h: Int): BooleanArray {
    val luma = IntArray(w * h) { i ->
      val c = px[i]
      (299 * ((c shr 16) and 0xFF) + 587 * ((c shr 8) and 0xFF) + 114 * (c and 0xFF)) / 1000
    }
    return PaperRegion.sobelEdges(luma, w, h)
  }

  private fun supportOf(px: IntArray, w: Int, h: Int, quad: List<EditMath.NPoint>): Double {
    return CornerDetect.edgeSupport(quad, edgeMapOf(px, w, h), w, h)
  }

  private fun maxShift(
    a: List<EditMath.NPoint>,
    b: List<EditMath.NPoint>,
    w: Int,
    h: Int
  ): Double {
    var worst = 0.0
    for (i in 0 until 4) {
      val dx = (a[i].x - b[i].x) * w
      val dy = (a[i].y - b[i].y) * h
      worst = maxOf(worst, sqrt(dx * dx + dy * dy) / maxOf(w, h))
    }
    return worst
  }

  private val page = listOf(
    EditMath.NPoint(0.25, 0.15),
    EditMath.NPoint(0.75, 0.12),
    EditMath.NPoint(0.78, 0.88),
    EditMath.NPoint(0.22, 0.85)
  )

  @Test
  fun `isSkinPixel detects the field thumb tones`() {
    // Sampled from /tmp/r9c/o1..o3.jpg (lit skin and shadowed skin).
    val skin = listOf(
      Triple(184, 128, 105),
      Triple(225, 179, 155),
      Triple(203, 165, 154),
      Triple(208, 174, 164),
      Triple(162, 96, 74),
      Triple(153, 85, 66),
      Triple(152, 90, 69),
      Triple(96, 27, 22),
      Triple(60, 30, 28)
    )
    for ((r, g, b) in skin) {
      assertTrue("rgb($r,$g,$b) must read as skin", EdgeRefine.isSkinPixel(r, g, b))
    }
  }

  @Test
  fun `isSkinPixel rejects paper screen laptop and desk`() {
    assertFalse(EdgeRefine.isSkinPixel(230, 228, 229))
    assertFalse(EdgeRefine.isSkinPixel(245, 243, 238))
    assertFalse(EdgeRefine.isSkinPixel(16, 16, 18))
    assertFalse(EdgeRefine.isSkinPixel(83, 110, 153))
    assertFalse(EdgeRefine.isSkinPixel(81, 100, 132))
  }

  @Test
  fun `refine tightens a loose coarse quad and improves support`() {
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    val coarse = loosen(page, 0.03, extraLeft = 0.02)
    val base = supportOf(px, w, h, coarse)
    val refined = EdgeRefine.refine(px, w, h, coarse)
    assertNotNull("a loose quad on a clean page must refine", refined)
    val after = supportOf(px, w, h, refined!!)
    assertTrue("support must improve ($base -> $after)", after > base)
    assertTrue(
      "must stay within 4 %, shift=${maxShift(coarse, refined, w, h)}",
      maxShift(coarse, refined, w, h) <= 0.04
    )
    assertTrue(EditMath.isValidQuad(refined))
    assertTrue(EditMath.quadArea(refined) < EditMath.quadArea(coarse))
  }

  @Test
  fun `refine excludes a thumb occluding the left edge`() {
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    // Thumb straddling the left edge midpoint (like o2/o3 p2-3).
    val midX = ((page[3].x + page[0].x) / 2) * (w - 1)
    val midY = ((page[3].y + page[0].y) / 2) * (h - 1)
    paintThumb(px, w, h, midX, midY, 42.0, 62.0)
    // Coarse quad pushed out over the thumb (the field shape).
    val coarse = loosen(page, 0.02, extraLeft = 0.035)
    val refined = EdgeRefine.refine(px, w, h, coarse)
    assertNotNull("an occluded side must extrapolate from its clean part", refined)
    // The refined left edge midpoint must move back toward the true edge.
    fun leftMid(q: List<EditMath.NPoint>): Pair<Double, Double> {
      val a = q[3]
      val b = q[0]
      return Pair((a.x + b.x) / 2 * (w - 1), (a.y + b.y) / 2 * (h - 1))
    }
    // Distance from a point to the TRUE left line.
    fun distToTrueLeft(x: Double, y: Double): Double {
      val ax = page[3].x * (w - 1)
      val ay = page[3].y * (h - 1)
      val bx = page[0].x * (w - 1)
      val by = page[0].y * (h - 1)
      val vx = bx - ax
      val vy = by - ay
      val len = sqrt(vx * vx + vy * vy)
      return abs((x - ax) * vy - (y - ay) * vx) / len
    }
    val (ccx, ccy) = leftMid(coarse)
    val (rcx, rcy) = leftMid(refined!!)
    val coarseErr = distToTrueLeft(ccx, ccy)
    val refinedErr = distToTrueLeft(rcx, rcy)
    assertTrue(
      "refined left edge must beat coarse ($refinedErr vs $coarseErr)",
      refinedErr < coarseErr * 0.6
    )
    assertTrue(
      "must stay within 4 %, shift=${maxShift(coarse, refined, w, h)}",
      maxShift(coarse, refined, w, h) <= 0.04
    )
    assertTrue(supportOf(px, w, h, refined) > supportOf(px, w, h, coarse))
  }

  @Test
  fun `refine does not drift onto an ink line hugging the edge`() {
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    // A full-length dark stripe ~2 % inside the left edge (a text
    // column hugging the margin): the fit must stay on the sheet edge.
    for (y in 0 until h) {
      for (x in (0.268 * (w - 1)).toInt()..(0.282 * (w - 1)).toInt()) {
        px[y * w + x] = (0xFF shl 24) or (40 shl 16) or (40 shl 8) or 40
      }
    }
    val refined = EdgeRefine.refine(px, w, h, page)
    if (refined != null) {
      assertTrue(
        "must not drift onto text, shift=${maxShift(page, refined, w, h)}",
        maxShift(page, refined, w, h) <= 0.005
      )
    }
  }

  @Test
  fun `refine accepts a verified fix that moves corners up to six percent`() {
    // R9c calibration: a coarse quad twisted ~6 deg about the centroid
    // (corners ~5 % off, side midpoints on the sheet edge) refines onto
    // the true lines with a support gain. The old 4 % shift gate would
    // veto this verified fix.
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    val cx = page.sumOf { it.x } / 4.0
    val cy = page.sumOf { it.y } / 4.0
    val theta = Math.toRadians(6.0)
    val coarse = page.map { p ->
      val dx = p.x - cx
      val dy = p.y - cy
      EditMath.NPoint(
        (cx + dx * kotlin.math.cos(theta) - dy * kotlin.math.sin(theta)).coerceIn(0.0, 1.0),
        (cy + dx * kotlin.math.sin(theta) + dy * kotlin.math.cos(theta)).coerceIn(0.0, 1.0)
      )
    }
    val coarseShift = maxShift(page, coarse, w, h)
    assertTrue("twist must exceed the old 4 % gate, shift=$coarseShift", coarseShift > 0.04)
    val base = supportOf(px, w, h, coarse)
    val refined = EdgeRefine.refine(px, w, h, coarse)
    assertNotNull("a verified fix must be accepted, base support=$base", refined)
    assertTrue(supportOf(px, w, h, refined!!) > base)
    assertTrue(
      "must stay within 6 %, shift=${maxShift(coarse, refined, w, h)}",
      maxShift(coarse, refined, w, h) <= 0.06
    )
    assertTrue(
      "must land on the sheet, error=${maxShift(page, refined, w, h)}",
      maxShift(page, refined, w, h) <= 0.02
    )
  }

  @Test
  fun `refine fixes three sides while a hopeless side stays coarse`() {
    // A uniform gray bar over the right side's band: no edges, no fit
    // there — but the other three loose sides must still tighten via a
    // drop-one mix.
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    // Gray out a band around the right side (side 1: TR -> BR).
    val gray = (0xFF shl 24) or (120 shl 16) or (120 shl 8) or 120
    for (y in 0 until h) {
      for (x in (0.70 * (w - 1)).toInt()..(0.90 * (w - 1)).toInt()) {
        px[y * w + x] = gray
      }
    }
    val coarse = loosen(page, 0.03, extraLeft = 0.02)
    val base = supportOf(px, w, h, coarse)
    val refined = EdgeRefine.refine(px, w, h, coarse)
    assertNotNull("three good sides must still refine, base support=$base", refined)
    assertTrue(supportOf(px, w, h, refined!!) > base)
    assertTrue(
      "must stay within 6 %, shift=${maxShift(coarse, refined, w, h)}",
      maxShift(coarse, refined, w, h) <= 0.06
    )
  }

  @Test
  fun `refine keeps a perfect quad`() {
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    val refined = EdgeRefine.refine(px, w, h, page)
    if (refined != null) {
      assertTrue(
        "a perfect quad must not move, shift=${maxShift(page, refined, w, h)}",
        maxShift(page, refined, w, h) <= 0.005
      )
    }
  }

  @Test
  fun `refine rejects a quad far off the page`() {
    val w = 800
    val h = 600
    val px = paintScene(w, h, page)
    val far = page.map { EditMath.NPoint((it.x + 0.08).coerceIn(0.0, 1.0), it.y) }
    assertNull(EdgeRefine.refine(px, w, h, far))
  }
}
