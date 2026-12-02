package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T33 S7: only `https:` URLs may leave the app through `openUrl`.
 */
class OpenUrlTest {

  @Test
  fun `accepts the published policy page`() {
    assertTrue(OpenUrl.isAllowedUrl("https://humalab.github.io/EntropIA-App/privacidad/"))
  }

  @Test
  fun `accepts plain https urls`() {
    assertTrue(OpenUrl.isAllowedUrl("https://example.com/x"))
  }

  @Test
  fun `rejects non-https schemes`() {
    assertFalse(OpenUrl.isAllowedUrl("http://humalab.github.io/EntropIA-App/privacidad/"))
    assertFalse(OpenUrl.isAllowedUrl("ftp://example.com/x"))
    assertFalse(OpenUrl.isAllowedUrl("javascript:alert(1)"))
    assertFalse(OpenUrl.isAllowedUrl("intent://example.com#Intent;scheme=https;end"))
  }

  @Test
  fun `rejects empty and null input`() {
    assertFalse(OpenUrl.isAllowedUrl(null))
    assertFalse(OpenUrl.isAllowedUrl(""))
  }

  @Test
  fun `error literals stay exact for the errors-ts mirror`() {
    assertEquals("Enlace no válido", OpenUrl.OPEN_URL_ERR_INVALID)
    assertEquals("No se pudo abrir el enlace", OpenUrl.OPEN_URL_ERR_FAILED)
  }
}
