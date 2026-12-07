package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T6 S7 phase-1c mode gate ([NeuralSettings], pure JVM): the neural
 * orientation only runs when every gate holds — a neural mode, the
 * per-feature toggle on, the ORT runtime packaged, and the model file
 * installed and verified. Anything else behaves exactly like today
 * (classic, null model).
 */
class NeuralSettingsTest {

  @Test
  fun `unknown blank and null modes fall back to classic`() {
    assertEquals(NeuralSettings.MODE_CLASSIC, NeuralSettings.normalizeMode(null))
    assertEquals(NeuralSettings.MODE_CLASSIC, NeuralSettings.normalizeMode(""))
    assertEquals(NeuralSettings.MODE_CLASSIC, NeuralSettings.normalizeMode("  "))
    assertEquals(NeuralSettings.MODE_CLASSIC, NeuralSettings.normalizeMode("turbo"))
    assertEquals(NeuralSettings.MODE_CLASSIC, NeuralSettings.normalizeMode("CLASSIC "))
  }

  @Test
  fun `smart and advanced survive normalization`() {
    assertEquals(NeuralSettings.MODE_SMART, NeuralSettings.normalizeMode("smart"))
    assertEquals(NeuralSettings.MODE_SMART, NeuralSettings.normalizeMode(" Smart "))
    assertEquals(NeuralSettings.MODE_ADVANCED, NeuralSettings.normalizeMode("ADVANCED"))
  }

  @Test
  fun `classic never uses the neural model`() {
    assertFalse(NeuralSettings.shouldUseNeural("classic", true, true, true))
    assertFalse(NeuralSettings.shouldUseNeural(null, true, true, true))
    assertFalse(NeuralSettings.shouldUseNeural("turbo", true, true, true))
  }

  @Test
  fun `smart and advanced use the neural model when everything is ready`() {
    assertTrue(NeuralSettings.shouldUseNeural("smart", true, true, true))
    assertTrue(NeuralSettings.shouldUseNeural("advanced", true, true, true))
  }

  @Test
  fun `a single missing gate disables the neural model`() {
    // Feature toggle off (default true, meaningful only off-classic).
    assertFalse(NeuralSettings.shouldUseNeural("smart", false, true, true))
    assertFalse(NeuralSettings.shouldUseNeural("advanced", false, true, true))
    // ORT runtime absent (entropia.neural=false): behaves like today.
    assertFalse(NeuralSettings.shouldUseNeural("smart", true, false, true))
    // Model not installed: behaves like today.
    assertFalse(NeuralSettings.shouldUseNeural("smart", true, true, false))
    assertFalse(NeuralSettings.shouldUseNeural("advanced", true, true, false))
  }

  @Test
  fun `orientation model id matches the catalog entry`() {
    assertEquals(
      ModelCatalog.byId(NeuralSettings.ORIENTATION_MODEL_ID)?.id,
      NeuralSettings.ORIENTATION_MODEL_ID
    )
  }

  @Test
  fun `corner model id matches the catalog entry`() {
    val spec = ModelCatalog.byId(NeuralSettings.CORNER_MODEL_ID)
    assertNotNull(spec)
    assertEquals("page-corners", spec!!.task)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
  }

  @Test
  fun `ocr model id matches the catalog entry`() {
    val spec = ModelCatalog.byId(NeuralSettings.OCR_MODEL_ID)
    assertNotNull(spec)
    assertEquals("text-recognition", spec!!.task)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
  }

  @Test
  fun `fast ocr model id matches the catalog entry`() {
    // T50 S4/S6: the fast model is a second optional entry (same tiny
    // det, tiny rec with its own dict), same tier, no mode gate.
    assertEquals("ocr-fast", NeuralSettings.OCR_FAST_MODEL_ID)
    val spec = ModelCatalog.byId(NeuralSettings.OCR_FAST_MODEL_ID)
    assertNotNull(spec)
    spec!!
    assertEquals("text-recognition-fast", spec.task)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("2ba1506+2612ab3", spec.version)
  }

  @Test
  fun `resolve ocr model id defaults to ocr and rejects unknown values`() {
    // T50 S4/S6: missing/blank means the full model; the two catalog
    // ids pass through; anything else is null (the command rejects
    // with OCR_ERR_FAILED, never a guess).
    assertEquals(NeuralSettings.OCR_MODEL_ID, NeuralSettings.resolveOcrModelId(null))
    assertEquals(NeuralSettings.OCR_MODEL_ID, NeuralSettings.resolveOcrModelId(""))
    assertEquals(NeuralSettings.OCR_MODEL_ID, NeuralSettings.resolveOcrModelId("   "))
    assertEquals(NeuralSettings.OCR_MODEL_ID, NeuralSettings.resolveOcrModelId("ocr"))
    assertEquals(NeuralSettings.OCR_MODEL_ID, NeuralSettings.resolveOcrModelId("  ocr  "))
    assertEquals(NeuralSettings.OCR_FAST_MODEL_ID, NeuralSettings.resolveOcrModelId("ocr-fast"))
    assertEquals(NeuralSettings.OCR_FAST_MODEL_ID, NeuralSettings.resolveOcrModelId("  ocr-fast  "))
    assertNull(NeuralSettings.resolveOcrModelId("fast"))
    assertNull(NeuralSettings.resolveOcrModelId("OCR"))
    assertNull(NeuralSettings.resolveOcrModelId("ocr-fast-2"))
    assertNull(NeuralSettings.resolveOcrModelId("uvdoc"))
  }

  @Test
  fun `ocr gate has no mode switch, only runtime and installed model`() {
    // D1: usable from every mode once downloaded; without the runtime
    // or the model the command rejects naming the missing model.
    assertTrue(NeuralSettings.shouldUseOcr(true, true))
    assertFalse(NeuralSettings.shouldUseOcr(false, true))
    assertFalse(NeuralSettings.shouldUseOcr(true, false))
    assertFalse(NeuralSettings.shouldUseOcr(false, false))
  }

  @Test
  fun `crop level clamps to 1-5 with default 3`() {
    assertEquals(3, NeuralSettings.parseCropLevel(null))
    assertEquals(3, NeuralSettings.parseCropLevel(""))
    assertEquals(3, NeuralSettings.parseCropLevel("  "))
    assertEquals(3, NeuralSettings.parseCropLevel("abc"))
    assertEquals(3, NeuralSettings.parseCropLevel("3"))
    assertEquals(1, NeuralSettings.parseCropLevel("1"))
    assertEquals(5, NeuralSettings.parseCropLevel("5"))
    assertEquals(1, NeuralSettings.parseCropLevel("0"))
    assertEquals(1, NeuralSettings.parseCropLevel("-4"))
    assertEquals(5, NeuralSettings.parseCropLevel("6"))
    assertEquals(5, NeuralSettings.parseCropLevel("99"))
    assertEquals(3, NeuralSettings.parseCropLevel("classic"))
  }

  @Test
  fun `page corners gate mirrors the orientation gate`() {
    // Same tiering: classic never, smart/advanced when everything is
    // ready, never with a single missing gate (feature toggle,
    // runtime, installed file).
    assertFalse(NeuralSettings.shouldUseCorners("classic", true, true, true))
    assertFalse(NeuralSettings.shouldUseCorners(null, true, true, true))
    assertTrue(NeuralSettings.shouldUseCorners("smart", true, true, true))
    assertTrue(NeuralSettings.shouldUseCorners("advanced", true, true, true))
    assertFalse(NeuralSettings.shouldUseCorners("smart", false, true, true))
    assertFalse(NeuralSettings.shouldUseCorners("advanced", true, false, true))
    assertFalse(NeuralSettings.shouldUseCorners("smart", true, true, false))
  }

  @Test
  fun `dewarp model id matches the catalog entry`() {
    val spec = ModelCatalog.byId(NeuralSettings.DEWARP_MODEL_ID)
    assertNotNull(spec)
    assertEquals("page-dewarp", spec!!.task)
    assertEquals(ModelTier.ADVANCED, spec.tier)
  }

  @Test
  fun `dewarp runs only in advanced mode with runtime and file ready`() {
    assertTrue(NeuralSettings.shouldUseDewarp("advanced", true, true))
    assertFalse(NeuralSettings.shouldUseDewarp("smart", true, true))
    assertFalse(NeuralSettings.shouldUseDewarp("classic", true, true))
    assertFalse(NeuralSettings.shouldUseDewarp(null, true, true))
    assertFalse(NeuralSettings.shouldUseDewarp("advanced", false, true))
    assertFalse(NeuralSettings.shouldUseDewarp("advanced", true, false))
  }

}
