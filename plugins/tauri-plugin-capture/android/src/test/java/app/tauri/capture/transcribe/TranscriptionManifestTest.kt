package app.tauri.capture.transcribe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Manifest pins the transcription foreground service: not exported,
 * `mediaProcessing|dataSync`, both runtime permissions, no
 * intent-filter (started only by explicit intents).
 */
class TranscriptionManifestTest {

  private fun manifestFile(): File {
    val candidates = listOf(
      File("src/main/AndroidManifest.xml"),
      File("plugins/tauri-plugin-capture/android/src/main/AndroidManifest.xml"),
      File("android/src/main/AndroidManifest.xml")
    )
    for (c in candidates) if (c.isFile) return c
    var dir = File(".").canonicalFile
    repeat(8) {
      val f = File(dir, "plugins/tauri-plugin-capture/android/src/main/AndroidManifest.xml")
      if (f.isFile) return f
      val g = File(dir, "src/main/AndroidManifest.xml")
      if (g.isFile && g.readText().contains("TranscriptionService")) return g
      dir = dir.parentFile ?: return@repeat
    }
    throw AssertionError("AndroidManifest.xml with TranscriptionService not found from ${File(".").canonicalPath}")
  }

  @Test
  fun `transcription service is pinned`() {
    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile())
    doc.documentElement.normalize()
    val services = doc.getElementsByTagName("service")
    var found = false
    for (i in 0 until services.length) {
      val el = services.item(i) as org.w3c.dom.Element
      val name = el.getAttribute("android:name")
      if (!name.contains("TranscriptionService")) continue
      found = true
      assertEquals("false", el.getAttribute("android:exported"))
      assertEquals("mediaProcessing|dataSync", el.getAttribute("android:foregroundServiceType"))
      assertEquals(0, el.getElementsByTagName("intent-filter").length)
    }
    assertTrue("TranscriptionService declaration missing", found)
    val text = manifestFile().readText()
    assertTrue(text.contains("FOREGROUND_SERVICE_MEDIA_PROCESSING"))
    assertTrue(text.contains("FOREGROUND_SERVICE_DATA_SYNC"))
  }

  @Test
  fun `time limit code exists`() {
    assertEquals("time_limit", TranscriptionErrors.TIME_LIMIT)
  }
}
