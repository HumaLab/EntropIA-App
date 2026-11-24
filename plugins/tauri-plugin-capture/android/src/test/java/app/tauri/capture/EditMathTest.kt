package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
