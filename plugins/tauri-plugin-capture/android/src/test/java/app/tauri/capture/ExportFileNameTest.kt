package app.tauri.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R8 share/save filename guard (JVM, no Android imports).
 *
 * Both export zips travel through the same FileProvider/SAF path:
 * `<lote>-<stamp>.entropia.zip` (package-v1, contract unchanged) and
 * `<lote>-<stamp>.pc.zip` (readable PC zip). Anything else — paths,
 * traversal, other extensions — is rejected before touching the disk.
 */
class ExportFileNameTest {

  @Test
  fun `accepts both export suffixes`() {
    assertTrue(CapturePlugin.isExportFileName("Lote prueba-20261124-0315.entropia.zip"))
    assertTrue(CapturePlugin.isExportFileName("Lote prueba-20261124-0315.pc.zip"))
    assertTrue(CapturePlugin.isExportFileName("a.pc.zip"))
  }

  @Test
  fun `rejects traversal and separators`() {
    assertFalse(CapturePlugin.isExportFileName("../export/x.pc.zip"))
    assertFalse(CapturePlugin.isExportFileName("sub/dir.pc.zip"))
    assertFalse(CapturePlugin.isExportFileName("back\\dir.pc.zip"))
    assertFalse(CapturePlugin.isExportFileName("x....pc.zip"))
    assertFalse(CapturePlugin.isExportFileName("..pc.zip"))
  }

  @Test
  fun `rejects other names and empty input`() {
    assertFalse(CapturePlugin.isExportFileName(null))
    assertFalse(CapturePlugin.isExportFileName(""))
    assertFalse(CapturePlugin.isExportFileName("entropia.zip"))
    assertFalse(CapturePlugin.isExportFileName("pc.zip"))
    assertFalse(CapturePlugin.isExportFileName("lote.zip"))
    assertFalse(CapturePlugin.isExportFileName("lote.entropia.zip.bak"))
    assertFalse(CapturePlugin.isExportFileName("lote.PC.ZIP"))
  }
}
