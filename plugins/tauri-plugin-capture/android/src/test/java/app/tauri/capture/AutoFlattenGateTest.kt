package app.tauri.capture

import app.tauri.capture.ml.NeuralSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T30-B S5/S7 RED: the automatic-flatten gate (Advanced mode + Settings
 * switch + runtime + grid weights; an applied page quad is checked at
 * the call site). Anything else keeps the geometric result.
 */
class AutoFlattenGateTest {

  @Test
  fun `auto flatten needs advanced mode`() {
    assertTrue(NeuralSettings.shouldAutoFlatten("advanced", true, true, true))
    assertFalse(NeuralSettings.shouldAutoFlatten("smart", true, true, true))
    assertFalse(NeuralSettings.shouldAutoFlatten("classic", true, true, true))
    assertFalse(NeuralSettings.shouldAutoFlatten(null, true, true, true))
    assertFalse(NeuralSettings.shouldAutoFlatten("turbo", true, true, true))
  }

  @Test
  fun `auto flatten needs the settings switch`() {
    assertFalse(NeuralSettings.shouldAutoFlatten("advanced", false, true, true))
  }

  @Test
  fun `auto flatten needs runtime and grid weights`() {
    assertFalse(NeuralSettings.shouldAutoFlatten("advanced", true, false, true))
    // Legacy-only install (manual flatten keeps working): the
    // automatic flatten is skipped.
    assertFalse(NeuralSettings.shouldAutoFlatten("advanced", true, true, false))
  }

  @Test
  fun `auto flatten defaults to off in the result`() {
    val result = AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
    assertFalse(result.dewarpAuto)
    assertEquals(null, result.dewarpModelVersion)
  }

  @Test
  fun `describe names the auto flatten decision`() {
    val base = AutoCorrect.Result(null, 0.0, AutoCorrect.CropFractions.ZERO, 0.0)
    assertTrue(AutoCorrect.describe(base).contains("dewarpAuto=false"))
    val flat = base.copy(dewarpAuto = true, dewarpModelVersion = "8d5f0e6")
    val line = AutoCorrect.describe(flat)
    assertTrue(line.contains("dewarpAuto=true"))
    assertTrue(line.contains("dewarpModelVersion=8d5f0e6"))
  }
}
