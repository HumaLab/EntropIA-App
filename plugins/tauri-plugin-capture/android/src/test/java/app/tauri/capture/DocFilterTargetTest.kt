package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T8 S6a (verification fix B1) JVM tests for the pure filter-target-size
 * math in [ImageEdit.filterTargetSize].
 *
 * Why only the math runs here: the actual pixel step must allocate an
 * Android `Bitmap`, and the JVM unit-test classpath only has android.jar
 * stubs (every call throws). So the Bitmap step is structured to be
 * correct by construction — [ImageEdit.applyDocFilter] never calls
 * `setPixels` on its input (which may be the *immutable* decoded bitmap
 * when EXIF orientation is normal) and always returns a fresh bitmap from
 * `Bitmap.createBitmap` — while every decision around it that is pure
 * is pinned here.
 */
class DocFilterTargetTest {

  @Test
  fun `under the cap the size is unchanged`() {
    assertEquals(Pair(6000, 4000), ImageEdit.filterTargetSize(6000, 4000))
    assertEquals(Pair(1, 1), ImageEdit.filterTargetSize(1, 1))
  }

  @Test
  fun `over the cap the output stays within the cap`() {
    val (w, h) = ImageEdit.filterTargetSize(10_000, 10_000)
    assertTrue("product ${w * h} must fit", w.toLong() * h <= ImageEdit.MAX_FILTER_PIXELS)
    assertTrue("must actually shrink", w < 10_000 && h < 10_000)
  }

  @Test
  fun `aspect ratio is preserved within rounding`() {
    val (w, h) = ImageEdit.filterTargetSize(12_000, 6_000)
    assertEquals(2.0, w.toDouble() / h, 0.01)
    assertTrue(w.toLong() * h <= ImageEdit.MAX_FILTER_PIXELS)
  }

  @Test
  fun `extreme panoramas never collapse to zero`() {
    val (w, h) = ImageEdit.filterTargetSize(100_000, 1_000)
    assertTrue(w >= 1 && h >= 1)
    assertTrue("panorama ${w}x${h} must fit", w.toLong() * h <= ImageEdit.MAX_FILTER_PIXELS)
    assertEquals(100.0, w.toDouble() / h, 1.0)
  }

  @Test
  fun `cap constant matches the documented memory budget`() {
    // ~10 B/px peak (4 native bitmap + 4 int[] + 2 scratch) × 24 MP.
    assertEquals(24_000_000L, ImageEdit.MAX_FILTER_PIXELS)
  }
}
