package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * T12 R3-02 stranded dewarp marker: `edit_photo` rejects a dewarp it
 * cannot run, and the message tells the two gates apart (Advanced mode
 * off vs the model missing) so the editor can name the recovery. Pure
 * JVM: the reason helper lives on the `CapturePlugin` companion next to
 * the other user-facing literals, mirrored by the TS `errors.ts` map.
 */
class DewarpErrorTest {

  @Test
  fun `literals stay exact for the TS error map`() {
    assertEquals(
      "El modelo de aplanado no está instalado",
      CapturePlugin.DEWARP_ERR_MODEL_NOT_INSTALLED,
    )
    assertEquals(
      "El aplanado necesita el modo Avanzada",
      CapturePlugin.DEWARP_ERR_NEEDS_ADVANCED,
    )
    assertEquals("No se pudo aplanar la página", CapturePlugin.DEWARP_ERR_FAILED)
  }

  @Test
  fun `anything but advanced reports the mode gate`() {
    assertEquals(
      CapturePlugin.DEWARP_ERR_NEEDS_ADVANCED,
      CapturePlugin.dewarpUnavailableError("classic"),
    )
    assertEquals(
      CapturePlugin.DEWARP_ERR_NEEDS_ADVANCED,
      CapturePlugin.dewarpUnavailableError("smart"),
    )
    assertEquals(
      CapturePlugin.DEWARP_ERR_NEEDS_ADVANCED,
      CapturePlugin.dewarpUnavailableError(null),
    )
    assertEquals(
      CapturePlugin.DEWARP_ERR_NEEDS_ADVANCED,
      CapturePlugin.dewarpUnavailableError("turbo"),
    )
  }

  @Test
  fun `advanced reports the missing model`() {
    assertEquals(
      CapturePlugin.DEWARP_ERR_MODEL_NOT_INSTALLED,
      CapturePlugin.dewarpUnavailableError("advanced"),
    )
  }

  @Test
  fun `the two gates read differently`() {
    assertNotEquals(
      CapturePlugin.dewarpUnavailableError("classic"),
      CapturePlugin.dewarpUnavailableError("advanced"),
    )
  }
}
