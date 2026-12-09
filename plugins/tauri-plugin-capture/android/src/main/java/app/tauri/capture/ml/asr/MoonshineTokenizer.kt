package app.tauri.capture.ml.asr

import java.io.File

/**
 * T1 S3/S4: decodes Moonshine token ids to text with the benched
 * `tokenizer.json` (byte-level BPE, no `tokenizers` dependency on
 * device: the vocab is parsed once from the JSON with a small
 * string-aware scanner, since `org.json` is an Android stub that
 * throws on the JVM unit-test classpath).
 *
 * Decode ports the Python `Tokenizer.decode` exactly for this file:
 * each id maps to its vocab string (specials `<unk>/<s>/</s>`
 * skipped by default), `<0xHH>` pieces become raw bytes, everything
 * else contributes its UTF-8 bytes; the bytes decode as UTF-8
 * (malformed sequences become U+FFFD, like Python `errors=replace`);
 * then `▁` becomes a space, runs fuse by concatenation, and exactly
 * one leading space is stripped (the file's `Strip(start=1)` —
 * verified: `▁▁H` decodes to ` H`, never `H`).
 *
 * Vocabulary size comes from the parsed ids (max id + 1), never
 * assumed: the greedy loop in [MoonshineAsr] reads the true size from
 * the logits tensor shape instead (review R3-006).
 */
class MoonshineTokenizer private constructor(
  private val idToToken: Map<Int, String>,
  private val specialContent: Map<Int, String>,
  private val specialIds: Set<Int>,
  val vocabSize: Int
) {

  sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Err(val failure: String) : Outcome<Nothing>
  }

  /**
   * Ports the Python `decode` for this file: specials skipped (or kept
   * literally), every other id to its vocab string — except maximal
   * runs of `<0xHH>` byte tokens, which decode atomically: strict
   * UTF-8 over the whole run, or one U+FFFD per byte when the run is
   * not valid (verified: `[C3,A1,F2]` -> three replacements even
   * though `C3 A1` alone is valid, while a wholly valid run decodes
   * whole). Then `▁` becomes a space and exactly one leading space is
   * stripped (the file's `Strip(start=1)` — verified: `▁▁H` keeps
   * one space).
   */
  fun decode(ids: List<Int>, skipSpecialTokens: Boolean = true): String {
    val sb = StringBuilder()
    var i = 0
    while (i < ids.size) {
      val id = ids[i]
      if (id in specialIds) {
        if (!skipSpecialTokens) {
          sb.append(specialContent[id] ?: "")
        }
        i++
        continue
      }
      val token = idToToken[id] ?: run {
        i++
        continue
      }
      if (byteToken(token) < 0) {
        sb.append(token)
        i++
        continue
      }
      val run = mutableListOf<Byte>()
      while (i < ids.size) {
        val rid = ids[i]
        if (rid in specialIds) break
        val rtok = idToToken[rid] ?: break
        val hex = byteToken(rtok)
        if (hex < 0) break
        run.add(hex.toByte())
        i++
      }
      sb.append(strictUtf8(run) ?: "\uFFFD".repeat(run.size))
    }
    var text = sb.toString()
    text = text.replace("▁", " ")
    if (text.startsWith(" ")) {
      text = text.substring(1)
    }
    return text
  }

  /**
   * Strict RFC 3629 UTF-8 decode (rejects overlongs, surrogates and
   * out-of-range codepoints, which lenient platform decoders accept).
   * Null when any byte is out of place; the caller then emits one
   * replacement per byte.
   */
  internal fun strictUtf8(bytes: List<Byte>): String? {
    val sb = StringBuilder()
    var i = 0
    while (i < bytes.size) {
      val b0 = bytes[i].toInt() and 0xFF
      if (b0 < 0x80) {
        sb.append(b0.toChar())
        i++
      } else if (b0 in 0xC2..0xDF) {
        if (i + 1 >= bytes.size) return null
        val b1 = bytes[i + 1].toInt() and 0xFF
        if (b1 !in 0x80..0xBF) return null
        sb.append(((b0 and 0x1F) shl 6 or (b1 and 0x3F)).toChar())
        i += 2
      } else if (b0 in 0xE0..0xEF) {
        if (i + 2 >= bytes.size) return null
        val b1 = bytes[i + 1].toInt() and 0xFF
        val b2 = bytes[i + 2].toInt() and 0xFF
        if (b1 !in 0x80..0xBF || b2 !in 0x80..0xBF) return null
        if (b0 == 0xE0 && b1 < 0xA0) return null
        if (b0 == 0xED && b1 > 0x9F) return null
        sb.append(((b0 and 0x0F) shl 12 or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)).toChar())
        i += 3
      } else if (b0 in 0xF0..0xF4) {
        if (i + 3 >= bytes.size) return null
        val b1 = bytes[i + 1].toInt() and 0xFF
        val b2 = bytes[i + 2].toInt() and 0xFF
        val b3 = bytes[i + 3].toInt() and 0xFF
        if (b1 !in 0x80..0xBF || b2 !in 0x80..0xBF || b3 !in 0x80..0xBF) return null
        if (b0 == 0xF0 && b1 < 0x90) return null
        if (b0 == 0xF4 && b1 > 0x8F) return null
        val cp = (b0 and 0x07) shl 18 or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
        sb.append(Character.toChars(cp))
        i += 4
      } else {
        return null
      }
    }
    return sb.toString()
  }

  companion object {
    private val BYTE_RE = Regex("<0x([0-9A-Fa-f]{2})>")
    private val PAIR_RE = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*(\\d+)")

    fun load(file: File): Outcome<MoonshineTokenizer> {
      val text: String
      try {
        text = file.readText(Charsets.UTF_8)
      } catch (t: Throwable) {
        return Outcome.Err("cannot read tokenizer.json: ${t.message}")
      }
      val vocabBlock = extractBlock(text, "\"vocab\"", '{', '}')
        ?: return Outcome.Err("tokenizer.json has no \"vocab\" object")
      val idToToken = LinkedHashMap<Int, String>()
      for (m in PAIR_RE.findAll(vocabBlock)) {
        val token = unescapeJson(m.groupValues[1]) ?: continue
        val id = m.groupValues[2].toIntOrNull() ?: continue
        idToToken[id] = token
      }
      if (idToToken.isEmpty()) {
        return Outcome.Err("tokenizer.json vocab parsed empty")
      }
      val specialContent = LinkedHashMap<Int, String>()
      val specialIds = LinkedHashSet<Int>()
      val addedBlock = extractBlock(text, "\"added_tokens\"", '[', ']')
      if (addedBlock != null) {
        for (obj in splitObjects(addedBlock)) {
          val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(obj)?.groupValues?.get(1)?.toIntOrNull()
            ?: continue
          val content = Regex("\"content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(obj)
            ?.groupValues?.get(1)?.let { unescapeJson(it) }
            ?: continue
          val special = Regex("\"special\"\\s*:\\s*(true|false)").find(obj)
            ?.groupValues?.get(1) == "true"
          if (special) {
            specialIds.add(id)
            specialContent[id] = content
          }
        }
      }
      val vocabSize = (idToToken.keys.maxOrNull() ?: -1) + 1
      return Outcome.Ok(MoonshineTokenizer(idToToken, specialContent, specialIds, vocabSize))
    }

    private fun byteToken(token: String): Int {
      val m = BYTE_RE.matchEntire(token) ?: return -1
      return m.groupValues[1].toIntOrNull(16) ?: -1
    }

    /** Balanced `{...}` / `[...]` block after [key], string-aware. */
    private fun extractBlock(text: String, key: String, open: Char, close: Char): String? {
      val ki = text.indexOf(key)
      if (ki < 0) return null
      var i = text.indexOf(open, ki + key.length)
      if (i < 0) return null
      val start = i
      var depth = 0
      var inString = false
      var escaped = false
      while (i < text.length) {
        val c = text[i]
        if (inString) {
          if (escaped) {
            escaped = false
          } else if (c == '\\') {
            escaped = true
          } else if (c == '"') {
            inString = false
          }
        } else {
          when (c) {
            '"' -> inString = true
            open -> depth++
            close -> {
              depth--
              if (depth == 0) return text.substring(start, i + 1)
            }
          }
        }
        i++
      }
      return null
    }

    /** Top-level `{...}` objects inside an array block, string-aware. */
    private fun splitObjects(arrayBlock: String): List<String> {
      val out = mutableListOf<String>()
      var i = 0
      while (i < arrayBlock.length) {
        if (arrayBlock[i] != '{') {
          i++
          continue
        }
        var depth = 0
        var inString = false
        var escaped = false
        val start = i
        while (i < arrayBlock.length) {
          val c = arrayBlock[i]
          if (inString) {
            if (escaped) {
              escaped = false
            } else if (c == '\\') {
              escaped = true
            } else if (c == '"') {
              inString = false
            }
          } else {
            when (c) {
              '"' -> inString = true
              '{' -> depth++
              '}' -> {
                depth--
                if (depth == 0) {
                  out.add(arrayBlock.substring(start, i + 1))
                  break
                }
              }
            }
          }
          i++
        }
        i++
      }
      return out
    }

    private fun unescapeJson(s: String): String? {
      val sb = StringBuilder(s.length)
      var i = 0
      while (i < s.length) {
        val c = s[i]
        if (c != '\\') {
          sb.append(c)
          i++
          continue
        }
        if (i + 1 >= s.length) return null
        when (s[i + 1]) {
          '"', '\\', '/' -> {
            sb.append(s[i + 1])
            i += 2
          }
          'b' -> {
            sb.append('\b')
            i += 2
          }
          'f' -> {
            sb.append('\u000C')
            i += 2
          }
          'n' -> {
            sb.append('\n')
            i += 2
          }
          'r' -> {
            sb.append('\r')
            i += 2
          }
          't' -> {
            sb.append('\t')
            i += 2
          }
          'u' -> {
            if (i + 5 >= s.length) return null
            val code = s.substring(i + 2, i + 6).toIntOrNull(16) ?: return null
            sb.append(code.toChar())
            i += 6
          }
          else -> return null
        }
      }
      return sb.toString()
    }
  }
}
