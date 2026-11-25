package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * JVM tests for the pure crop-corner math [EditMath].
 *
 * Cases mirror the Vitest suite `apps/mobile/src/lib/image-edit.test.ts` so
 * both sides agree; the straighten bound also covers
 * [ImageEdit.MAX_STRAIGHTEN_DEGREES] through [EditMath.clampStraighten].
 */
class EditMathTest {

  @Test
  fun `clampUnit clamps to zero one`() {
    assertEquals(0.0, EditMath.clampUnit(-0.5), 0.0)
    assertEquals(1.0, EditMath.clampUnit(1.5), 0.0)
    assertEquals(0.25, EditMath.clampUnit(0.25), 0.0)
  }

  @Test
  fun `normalizeRotation normalizes arbitrary degrees`() {
    assertEquals(90.0, EditMath.normalizeRotation(450.0), 0.0)
    assertEquals(270.0, EditMath.normalizeRotation(-90.0), 0.0)
    assertEquals(0.0, EditMath.normalizeRotation(360.0), 0.0)
  }

  @Test
  fun `rotationSteps maps right angles to quarter turns`() {
    assertEquals(1, EditMath.rotationSteps(90.0))
    assertEquals(2, EditMath.rotationSteps(180.0))
    assertEquals(3, EditMath.rotationSteps(270.0))
    assertEquals(0, EditMath.rotationSteps(0.0))
  }

  @Test
  fun `rotationSteps wraps full turns and negatives`() {
    assertEquals(1, EditMath.rotationSteps(450.0))
    assertEquals(3, EditMath.rotationSteps(-90.0))
    assertEquals(0, EditMath.rotationSteps(360.0))
  }

  @Test
  fun `orderCorners orders axis aligned rectangle as TL TR BR BL`() {
    val shuffled = listOf(
      EditMath.NPoint(0.8, 0.9),
      EditMath.NPoint(0.1, 0.2),
      EditMath.NPoint(0.8, 0.2),
      EditMath.NPoint(0.1, 0.9)
    )
    val ordered = EditMath.orderCorners(shuffled)
    assertEquals(
      listOf(
        EditMath.NPoint(0.1, 0.2),
        EditMath.NPoint(0.8, 0.2),
        EditMath.NPoint(0.8, 0.9),
        EditMath.NPoint(0.1, 0.9)
      ),
      ordered
    )
  }

  @Test
  fun `orderCorners keeps rotated quad winding TL TR BR BL`() {
    val quad = listOf(
      EditMath.NPoint(0.2, 0.1),
      EditMath.NPoint(0.9, 0.3),
      EditMath.NPoint(0.7, 0.9),
      EditMath.NPoint(0.1, 0.7)
    )
    val (tl, tr, br, bl) = EditMath.orderCorners(quad)
    // Top edge above bottom edge, left edge left of right edge.
    assertTrue(tl.y + br.y <= tr.y + bl.y + 0.001)
    assertTrue(tl.x <= tr.x)
    assertTrue(bl.x <= br.x)
    assertTrue(EditMath.isValidQuad(listOf(tl, tr, br, bl)))
  }

  @Test
  fun `orderCorners throws on anything but four points`() {
    try {
      EditMath.orderCorners(listOf(EditMath.NPoint(0.0, 0.0)))
      fail("expected IllegalArgumentException")
    } catch (_: IllegalArgumentException) {
    }
  }

  @Test
  fun `rectToQuad converts unit rect to four corners with positive area`() {
    val quad = EditMath.rectToQuad(0.1, 0.2, 0.5, 0.4)
    assertEquals(4, quad.size)
    assertTrue(EditMath.quadArea(quad) > 0.0)
    val expected = listOf(
      EditMath.NPoint(0.1, 0.2),
      EditMath.NPoint(0.6, 0.2),
      EditMath.NPoint(0.6, 0.6),
      EditMath.NPoint(0.1, 0.6)
    )
    quad.zip(expected).forEach { (got, want) ->
      assertEquals(want.x, got.x, 1e-12)
      assertEquals(want.y, got.y, 1e-12)
    }
  }

  @Test
  fun `isValidQuad rejects degenerate or out of range quads`() {
    assertTrue(EditMath.isValidQuad(EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)))
    assertFalse(EditMath.isValidQuad(EditMath.rectToQuad(0.0, 0.0, 0.0, 1.0)))
    assertFalse(
      EditMath.isValidQuad(
        listOf(
          EditMath.NPoint(0.0, 0.0),
          EditMath.NPoint(1.0, 0.0),
          EditMath.NPoint(1.0, 1.0),
          EditMath.NPoint(2.0, 1.0)
        )
      )
    )
  }

  @Test
  fun `clampStraighten keeps small angles and caps at bound`() {
    assertEquals(10.0, EditMath.clampStraighten(10.0, ImageEdit.MAX_STRAIGHTEN_DEGREES), 0.0)
    assertEquals(-10.0, EditMath.clampStraighten(-10.0, ImageEdit.MAX_STRAIGHTEN_DEGREES), 0.0)
    assertEquals(15.0, EditMath.clampStraighten(30.0, ImageEdit.MAX_STRAIGHTEN_DEGREES), 0.0)
    assertEquals(-15.0, EditMath.clampStraighten(-30.0, ImageEdit.MAX_STRAIGHTEN_DEGREES), 0.0)
    assertEquals(15.0, ImageEdit.MAX_STRAIGHTEN_DEGREES, 0.0)
  }

  // T9 S6b: Zhang & He projective aspect (own implementation, idea only from
  // DocuScan WarpTarget which ports Apache code and is not copied).
  // Shared fixtures with apps/mobile/src/lib/image-edit.test.ts (e).

  @Test
  fun `estimateAspect fronto-parallel A4 returns one over sqrt two`() {
    val quad = EditMath.rectToQuad(0.25, 0.1, 0.282842712474619, 0.4)
    val aspect = EditMath.estimateAspect(quad, 1000, 1000)
    assertNotNull(aspect)
    assertEquals(1.0 / kotlin.math.sqrt(2.0), aspect!!, 1e-6)
  }

  @Test
  fun `estimateAspect tilted A4 recovers true ratio within two percent`() {
    // Synthetic pinhole: f = image width, pitch 30 deg + yaw 10 deg,
    // A4 210x297 at z = 1000. Same numbers in the Vitest mirror.
    val quad = listOf(
      EditMath.NPoint(0.3769475955253341, 0.3639262889028854),
      EditMath.NPoint(0.5996114437352287, 0.35846532218972293),
      EditMath.NPoint(0.6102468604828234, 0.6219130947237376),
      EditMath.NPoint(0.4170650851203298, 0.6178395374723953)
    )
    val aspect = EditMath.estimateAspect(quad, 1000, 1000)
    assertNotNull(aspect)
    assertEquals(210.0 / 297.0, aspect!!, 0.02 * (210.0 / 297.0))
  }

  @Test
  fun `estimateAspect tilted square returns one`() {
    val quad = listOf(
      EditMath.NPoint(0.38930845989319995, 0.41054606444745967),
      EditMath.NPoint(0.5962062001406613, 0.40721767372062295),
      EditMath.NPoint(0.6038528164753653, 0.5839273095574754),
      EditMath.NPoint(0.41580918041484605, 0.5811945600289482)
    )
    val aspect = EditMath.estimateAspect(quad, 1000, 1000)
    assertNotNull(aspect)
    assertEquals(1.0, aspect!!, 0.02)
  }

  @Test
  fun `estimateAspect degenerate returns null without throwing`() {
    val collinear = listOf(
      EditMath.NPoint(0.1, 0.1),
      EditMath.NPoint(0.3, 0.3),
      EditMath.NPoint(0.5, 0.5),
      EditMath.NPoint(0.7, 0.7)
    )
    assertNull(EditMath.estimateAspect(collinear, 1000, 1000))
    val tiny = listOf(
      EditMath.NPoint(0.5, 0.5),
      EditMath.NPoint(0.5001, 0.5),
      EditMath.NPoint(0.5001, 0.5001),
      EditMath.NPoint(0.5, 0.5001)
    )
    assertNull(EditMath.estimateAspect(tiny, 1000, 1000))
    // Never throws: bad sizes and wrong count also give null.
    assertNull(EditMath.estimateAspect(collinear, 0, 1000))
    assertNull(EditMath.estimateAspect(listOf(EditMath.NPoint(0.0, 0.0)), 1000, 1000))
  }

  @Test
  fun `quadTargetSize fronto-parallel matches legacy max-edge size`() {
    val quad = EditMath.rectToQuad(0.25, 0.1, 0.282842712474619, 0.4)
    val (w, h) = EditMath.quadTargetSize(quad, 1000, 1000)
    assertEquals(283, w)
    assertEquals(400, h)
  }

  @Test
  fun `quadTargetSize tilted keeps long side and derives other from aspect`() {
    val quad = listOf(
      EditMath.NPoint(0.3769475955253341, 0.3639262889028854),
      EditMath.NPoint(0.5996114437352287, 0.35846532218972293),
      EditMath.NPoint(0.6102468604828234, 0.6219130947237376),
      EditMath.NPoint(0.4170650851203298, 0.6178395374723953)
    )
    val (w, h) = EditMath.quadTargetSize(quad, 1000, 1000)
    assertEquals(264, h)
    assertEquals(186, w)
    assertEquals(210.0 / 297.0, w.toDouble() / h.toDouble(), 0.02)
  }

  @Test
  fun `quadTargetSize never exceeds MAX_PIXELS`() {
    val quad = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val (w, h) = EditMath.quadTargetSize(quad, 15000, 15000)
    assertTrue(w.toLong() * h <= ImageEdit.MAX_PIXELS)
  }

  @Test
  fun `isSimpleQuad rejects self-intersecting bow-ties`() {
    val ok = EditMath.rectToQuad(0.1, 0.1, 0.8, 0.8)
    assertTrue(EditMath.isSimpleQuad(ok))
    assertTrue(EditMath.isValidQuad(ok))
    val bowtie = listOf(
      EditMath.NPoint(0.1, 0.1),
      EditMath.NPoint(0.9, 0.9),
      EditMath.NPoint(0.9, 0.1),
      EditMath.NPoint(0.1, 0.9)
    )
    assertFalse(EditMath.isSimpleQuad(bowtie))
    assertFalse(EditMath.isValidQuad(bowtie))
  }

  @Test
  fun `APPLY_ORDER pins quad before rotation before filter`() {
    // Mirrors quad-editor.ts EDIT_APPLY_ORDER: the quad applies to the
    // oriented original, then rotation steps, then the filter.
    assertEquals(
      listOf("oriented-original", "quad", "rotation", "straighten", "filter"),
      EditMath.APPLY_ORDER
    )
  }

  @Test
  fun `insetQuad on a full frame matches the inset rect`() {
    // S9c: the margin trim measured on the warped downscale folds into
    // the accepted quad by moving the corners inward along the edges.
    // On a full frame the fold is exactly the inset rectangle.
    val full = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val inset = EditMath.insetQuad(full, 0.05, 0.04, 0.06, 0.03)
    val want = EditMath.rectToQuad(0.05, 0.04, 0.89, 0.93)
    for (i in 0 until 4) {
      assertEquals(want[i].x, inset[i].x, 1e-9)
      assertEquals(want[i].y, inset[i].y, 1e-9)
    }
  }

  @Test
  fun `insetQuad with zero margins is the identity`() {
    val quad = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val same = EditMath.insetQuad(quad, 0.0, 0.0, 0.0, 0.0)
    for (i in 0 until 4) {
      assertEquals(quad[i].x, same[i].x, 1e-9)
      assertEquals(quad[i].y, same[i].y, 1e-9)
    }
  }

  @Test
  fun `insetQuad keeps a perspective quad valid and shrinks it`() {
    val quad = listOf(
      EditMath.NPoint(0.20, 0.15),
      EditMath.NPoint(0.82, 0.22),
      EditMath.NPoint(0.75, 0.88),
      EditMath.NPoint(0.12, 0.80)
    )
    val before = EditMath.quadArea(quad)
    val inset = EditMath.insetQuad(quad, 0.05, 0.05, 0.05, 0.05)
    assertTrue(EditMath.isValidQuad(inset))
    assertTrue(EditMath.quadArea(inset) < before)
    // Corners move inward: each inset corner stays inside the original.
    for (p in inset) {
      assertTrue(p.x in 0.0..1.0 && p.y in 0.0..1.0)
    }
  }

  @Test
  fun `insetQuad clamps wild margins instead of collapsing`() {
    val full = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    val inset = EditMath.insetQuad(full, 0.9, 0.9, 0.9, 0.9)
    assertTrue(EditMath.isValidQuad(inset))
    assertTrue(EditMath.quadArea(inset) < EditMath.quadArea(full))
  }

  // R9c S9a: Zhang & He with a known focal length (EXIF) + standard-paper
  // snap. Shared fixtures with apps/mobile/src/lib/image-edit.test.ts:
  // same inputs, same results. The steep-tilt loose quad is a synthetic
  // S22 shot (f35 = 24 mm, pitch 45 deg + yaw 8 deg, A4 210x297, corners
  // pushed outward 3 % with the left side 3 % further out, like a thumb
  // over the margin): the unknown-f path returns null while known-f lands
  // within 2 % of 1/sqrt(2).
  private val looseSteepQuad = listOf(
    EditMath.NPoint(0.3894340030603214, 0.4269410881652562),
    EditMath.NPoint(0.5833676885092378, 0.4267122299199624),
    EditMath.NPoint(0.5912894181462264, 0.5608056092281803),
    EditMath.NPoint(0.4309021496034363, 0.5612572246566437)
  )
  private val looseW = 765
  private val looseH = 1020
  private val looseFocalPx = 680.0
  private val a4Ratio = 210.0 / 297.0

  @Test
  fun `estimateAspect unknown returns null on the asymmetrically loose steep quad`() {
    assertNull(EditMath.estimateAspect(looseSteepQuad, looseW, looseH))
  }

  @Test
  fun `estimateAspect with known focal recovers A4 within two percent`() {
    val aspect = EditMath.estimateAspect(looseSteepQuad, looseW, looseH, looseFocalPx)
    assertNotNull(aspect)
    assertEquals(a4Ratio, aspect!!, 0.02 * a4Ratio)
  }

  @Test
  fun `estimateAspect known focal with null NaN or non-positive falls back`() {
    val fr = EditMath.rectToQuad(0.25, 0.1, 0.282842712474619, 0.4)
    val want = 1.0 / kotlin.math.sqrt(2.0)
    assertEquals(want, EditMath.estimateAspect(fr, 1000, 1000, null)!!, 1e-6)
    assertEquals(want, EditMath.estimateAspect(fr, 1000, 1000, Double.NaN)!!, 1e-6)
    assertEquals(want, EditMath.estimateAspect(fr, 1000, 1000, 0.0)!!, 1e-6)
    assertEquals(want, EditMath.estimateAspect(fr, 1000, 1000, -5.0)!!, 1e-6)
  }

  @Test
  fun `estimateAspect with known focal keeps the existing tilted fixture`() {
    val quad = listOf(
      EditMath.NPoint(0.3769475955253341, 0.3639262889028854),
      EditMath.NPoint(0.5996114437352287, 0.35846532218972293),
      EditMath.NPoint(0.6102468604828234, 0.6219130947237376),
      EditMath.NPoint(0.4170650851203298, 0.6178395374723953)
    )
    val aspect = EditMath.estimateAspect(quad, 1000, 1000, 1000.0)
    assertNotNull(aspect)
    assertEquals(a4Ratio, aspect!!, 0.02 * a4Ratio)
  }

  @Test
  fun `snapAspect snaps A4 Oficio and Carta within four percent both orientations`() {
    assertEquals(1.0 / kotlin.math.sqrt(2.0), EditMath.snapAspect(0.7071), 0.0)
    assertEquals(kotlin.math.sqrt(2.0), EditMath.snapAspect(1.4142), 0.0)
    assertEquals(1.0 / kotlin.math.sqrt(2.0), EditMath.snapAspect(0.7071 * 1.03), 0.0)
    assertEquals(216.0 / 340.0, EditMath.snapAspect(0.6353), 0.0)
    assertEquals(340.0 / 216.0, EditMath.snapAspect(1.574), 0.0)
    assertEquals(8.5 / 11.0, EditMath.snapAspect(0.7727), 0.0)
    assertEquals(11.0 / 8.5, EditMath.snapAspect(1.2941), 0.0)
  }

  @Test
  fun `snapAspect leaves non-paper ratios alone`() {
    assertEquals(1.0, EditMath.snapAspect(1.0), 0.0)
    assertEquals(0.5, EditMath.snapAspect(0.5), 0.0)
    assertEquals(2.0, EditMath.snapAspect(2.0), 0.0)
  }

  @Test
  fun `quadTargetSize without focal falls back to landscape side lengths`() {
    // The field bug: side-length mean on the loose steep quad.
    val (w, h) = EditMath.quadTargetSize(looseSteepQuad, looseW, looseH)
    assertTrue("expected landscape fallback, got ${w}x${h}", w > h)
  }

  @Test
  fun `quadTargetSize with known focal recovers portrait A4`() {
    val (w, h) = EditMath.quadTargetSize(looseSteepQuad, looseW, looseH, looseFocalPx)
    assertTrue("expected portrait, got ${w}x${h}", h > w)
    assertEquals(1.0 / kotlin.math.sqrt(2.0), w.toDouble() / h, 0.02)
  }

  @Test
  fun `isNearFullFrame detects the whole frame`() {
    assertTrue(EditMath.isNearFullFrame(EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)))
    assertTrue(EditMath.isNearFullFrame(EditMath.rectToQuad(0.02, 0.02, 0.96, 0.96)))
    assertFalse(EditMath.isNearFullFrame(EditMath.rectToQuad(0.2, 0.2, 0.6, 0.6)))
  }

  @Test
  fun `quadTargetSize skips the snap on a full frame`() {
    // 120x90 (4:3, within 4 % of the Carta reciprocal): identity wins.
    val full = EditMath.rectToQuad(0.0, 0.0, 1.0, 1.0)
    assertEquals(Pair(120, 90), EditMath.quadTargetSize(full, 120, 90))
  }

  @Test
  fun `focalRatioFromExif reads 35mm equivalent first`() {
    assertEquals(24.0 / 36.0, ImageEdit.focalRatioFromExif(24, Double.NaN, Double.NaN, 0, 4080)!!, 1e-9)
    assertEquals(26.0 / 36.0, ImageEdit.focalRatioFromExif(26, 5.4, 100.0, 2, 4080)!!, 1e-9)
  }

  @Test
  fun `focalRatioFromExif falls back to focal length plus sensor pitch`() {
    // 5.4 mm lens, 2540 px/in focal-plane pitch: 100 px/mm, 540 px at
    // full width 1080 -> ratio 0.5.
    val ratio = ImageEdit.focalRatioFromExif(0, 5.4, 2540.0, 2, 1080)
    assertNotNull(ratio)
    assertEquals(0.5, ratio!!, 1e-9)
  }

  @Test
  fun `focalRatioFromExif rejects garbage`() {
    assertNull(ImageEdit.focalRatioFromExif(0, Double.NaN, Double.NaN, 0, 4080))
    assertNull(ImageEdit.focalRatioFromExif(500, Double.NaN, Double.NaN, 0, 4080))
    assertNull(ImageEdit.focalRatioFromExif(0, -2.0, 100.0, 2, 4080))
  }
}
