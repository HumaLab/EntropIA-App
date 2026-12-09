package app.tauri.capture.ml.asr

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * T1 S3/S4/S8: pure decode tests for [MoonshineTokenizer] (no ORT, no
 * models). Expectations were produced by the desktop `tokenizers`
 * library against the benched `tokenizer.json`
 * (`/tmp/entropia-ml/asr/models/moonshine-streaming-tiny-es/`):
 * byte-level BPE with `▁`->space, byte-fallback, fuse and one leading
 * space stripped, `<unk>/<s>/</s>` skipped by default.
 */
class MoonshineTokenizerTest {

  private fun tokenizer(): MoonshineTokenizer {
    val file = File("/tmp/entropia-ml/asr/models/moonshine-streaming-tiny-es/tokenizer.json")
    org.junit.Assume.assumeTrue("needs bench tokenizer.json", file.isFile)
    return when (val out = MoonshineTokenizer.load(file)) {
      is MoonshineTokenizer.Outcome.Ok -> out.value
      is MoonshineTokenizer.Outcome.Err -> throw AssertionError(out.failure)
    }
  }

  @Test
  fun `vocab size matches the benched tokenizer`() {
    assertEquals(12288, tokenizer().vocabSize)
  }

  @Test
  fun `empty and specials-only decode to empty`() {
    val tok = tokenizer()
    assertEquals("", tok.decode(emptyList()))
    assertEquals("", tok.decode(listOf(1)))
    assertEquals("", tok.decode(listOf(2)))
    assertEquals("", tok.decode(listOf(0)))
    assertEquals("", tok.decode(listOf(1, 2)))
  }

  @Test
  fun `specials are skipped by default`() {
    assertEquals("án", tokenizer().decode(listOf(1, 500, 2)))
  }

  @Test
  fun `single byte fallbacks decode like python`() {
    val tok = tokenizer()
    assertEquals("�", tok.decode(listOf(220)))
    assertEquals("��", tok.decode(listOf(13, 245)))
  }

  @Test
  fun `word pieces fuse and the leading space is stripped`() {
    val tok = tokenizer()
    assertEquals("hola mundo", tok.decode(listOf(3094, 806)))
    assertEquals("ánuevac", tok.decode(listOf(2649, 600, 700)))
    assertEquals("Hello", tok.decode(listOf(507, 5075)))
    assertEquals("esto parece", tok.decode(listOf(487, 1166)))
  }

  @Test
  fun `multi-byte emoji round-trips through byte fallback`() {
    assertEquals("\uD83E\uDDE1", tokenizer().decode(listOf(12287)))
  }

  @Test
  fun `byte runs decode atomically like python`() {
    // 0x0A/0xC3/0xA1/0xF2 runs: valid runs decode whole, any
    // invalidity turns the whole run into one replacement per byte.
    val tok = tokenizer()
    assertEquals("\n\n", tok.decode(listOf(13, 13)))
    assertEquals("\u00e1", tok.decode(listOf(198, 164)))
    assertEquals("\uFFFD\uFFFD\uFFFD", tok.decode(listOf(198, 164, 245)))
    assertEquals("\uFFFD\uFFFD\uFFFD", tok.decode(listOf(245, 198, 164)))
    assertEquals("\n\u00e1", tok.decode(listOf(13, 198, 164)))
    assertEquals(
      "\uD83E\uDDE1",
      tok.decode(listOf(243, 162, 170, 164))
    )
  }

  @Test
  fun `kept specials render literally when skipping is off`() {
    val tok = tokenizer()
    assertEquals("<s>án</s>", tok.decode(listOf(1, 500, 2), skipSpecialTokens = false))
    assertEquals("<unk>", tok.decode(listOf(0), skipSpecialTokens = false))
  }

  @Test
  fun `space-sensitive pair decodes exactly like the desktop tokenizer`() {
    // The one known device-vs-desktop divergence (utt
    // 10084850086754329587): desktop `¿cierto?`, device `¿ cierto?`.
    val tok = tokenizer()
    assertEquals("¿cierto?", tok.decode(listOf(362, 6562, 11156)))
    assertEquals("¿ cierto?", tok.decode(listOf(362, 1576, 11156)))
  }
}
