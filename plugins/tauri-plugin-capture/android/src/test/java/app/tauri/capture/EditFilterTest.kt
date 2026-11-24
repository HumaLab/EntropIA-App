package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * T8 S6a JVM tests for the edited-output filter option: parsing, the
 * `original` default, and the pin that `original` skips every pixel
 * operation (exactly the pipeline from before the filter existed).
 */
class EditFilterTest {

  @Test
  fun `missing filter defaults to original`() {
    assertEquals(EditFilter.ORIGINAL, EditFilter.parse(null))
  }

  @Test
  fun `each documented value parses`() {
    assertEquals(EditFilter.ORIGINAL, EditFilter.parse("original"))
    assertEquals(EditFilter.ENHANCED, EditFilter.parse("enhanced"))
    assertEquals(EditFilter.BW, EditFilter.parse("bw"))
  }

  @Test
  fun `unknown filter is rejected`() {
    for (bad in listOf("", "sepia", "ORIGINAL", "Enhanced", "b/w", "bw ")) {
      try {
        EditFilter.parse(bad)
        fail("expected EditFailure for filter '$bad'")
      } catch (e: ImageEdit.EditFailure) {
        // Expected: a clear message, never a silent default.
      }
    }
  }

  @Test
  fun `original needs no pixel work`() {
    // Pin: ORIGINAL is the only filter that leaves the pixels alone, so
    // the default path is byte-for-byte the pre-filter pipeline.
    assertTrue(EditFilter.ORIGINAL.isOriginal)
    assertFalse(EditFilter.ENHANCED.isOriginal)
    assertFalse(EditFilter.BW.isOriginal)
  }

  @Test
  fun `filter serializes to the documented wire values`() {
    assertEquals("original", EditFilter.ORIGINAL.wire)
    assertEquals("enhanced", EditFilter.ENHANCED.wire)
    assertEquals("bw", EditFilter.BW.wire)
  }
}
