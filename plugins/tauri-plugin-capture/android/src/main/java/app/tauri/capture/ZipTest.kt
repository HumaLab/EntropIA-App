package app.tauri.capture

import android.app.Activity
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Failure with a Spanish message ready to show in the phase-0 UI. */
class ZipTestFailure(message: String) : Exception(message)

/**
 * Phase-0 Zip64 measurement tool (S8e/S8f), not the final export.
 *
 * Generates a deterministic payload of 512 MiB files under
 * `filesDir/zip-test/payload/`, packs it into `cacheDir/export/zip-test.zip`
 * with [ZipOutputStream] in STORED mode (precomputed CRC32 + size per
 * entry, Zip64 kicks in automatically past 4 GiB), and writes a BagIt-style
 * `manifest-sha256.txt` entry (`<sha256>  data/<name>` per file).
 *
 * Everything streams with a fixed 1 MiB buffer; no file is ever loaded
 * into memory. Callers run these functions on a background thread and
 * resolve the Tauri `Invoke` when done, so the UI never blocks. No
 * foreground service is needed: the work only runs while the UI stays
 * open (Android 16 rules).
 */
internal object ZipTest {
  /** Directory for the generated payload, inside the app's filesDir. */
  const val PAYLOAD_DIR = "zip-test/payload"

  /** Directory for the test zip, inside the app's cacheDir. */
  const val EXPORT_DIR = "export"

  const val ZIP_NAME = "zip-test.zip"

  const val MANIFEST_NAME = "manifest-sha256.txt"

  /** Each payload file weighs 512 MiB. */
  const val FILE_SIZE = 512L * 1024 * 1024

  /** Fixed streaming buffer: 1 MiB. */
  const val CHUNK = 1024 * 1024

  /** Default payload: 4608 MB, i.e. more than 4 GiB. */
  const val DEFAULT_TOTAL_MB = 4608L

  /** Free-space margin required on top of payload + zip: 1 GiB. */
  const val MARGIN = 1024L * 1024 * 1024

  /** Base seed for the deterministic pseudo-random payload. */
  const val SEED = 0x5EED42L

  data class PayloadReport(
    val filesCount: Int,
    val totalBytes: Long,
    val elapsedMs: Long,
    val freeBefore: Long,
    val freeAfter: Long
  )

  data class ZipReport(
    val entries: Int,
    val zipBytes: Long,
    val elapsedMs: Long,
    val peakHeapBytes: Long,
    val freeBefore: Long,
    val freeAfter: Long,
    val path: String
  )

  data class CopyReport(val bytesWritten: Long, val elapsedMs: Long)

  data class DeleteReport(val deletedFiles: Int, val freedBytes: Long)

  fun payloadDir(activity: Activity): File {
    return File(activity.filesDir, PAYLOAD_DIR)
  }

  fun zipFile(activity: Activity): File {
    return File(File(activity.cacheDir, EXPORT_DIR), ZIP_NAME)
  }

  fun freeBytes(dir: File): Long {
    return try {
      StatFs(dir.absolutePath).availableBytes
    } catch (_: Exception) {
      0L
    }
  }

  fun formatGb(bytes: Long): String {
    return String.format(Locale.US, "%.1f", bytes / 1073741824.0)
  }

  private fun heapUsed(): Long {
    val rt = Runtime.getRuntime()
    return rt.totalMemory() - rt.freeMemory()
  }

  private fun fileName(index: Int): String {
    return String.format(Locale.US, "payload-%03d.bin", index)
  }

  /**
   * Writes [totalMb] MiB of deterministic pseudo-random bytes in 512 MiB
   * files. Refuses in Spanish when free space < payload + zip + 1 GiB.
   */
  fun makePayload(activity: Activity, totalMb: Long?): PayloadReport {
    val wantedMb = totalMb ?: DEFAULT_TOTAL_MB
    if (wantedMb < 1) {
      throw ZipTestFailure("Cantidad inválida: tiene que ser al menos 1 MB")
    }
    val target = wantedMb * 1024 * 1024
    val dir = payloadDir(activity)
    val freeBefore = freeBytes(activity.filesDir)
    val required = target + target + MARGIN
    if (freeBefore < required) {
      throw ZipTestFailure(
        "Espacio insuficiente: se necesitan ${formatGb(required)} GB libres " +
          "(datos ${formatGb(target)} GB + zip ${formatGb(target)} GB + 1 GB de margen), " +
          "hay ${formatGb(freeBefore)} GB libres"
      )
    }
    val start = SystemClock.elapsedRealtime()
    try {
      if (dir.exists()) dir.deleteRecursively()
      dir.mkdirs()
      var written = 0L
      var index = 0
      val chunk = ByteArray(CHUNK)
      while (written < target) {
        val size = minOf(FILE_SIZE, target - written)
        val file = File(dir, fileName(index))
        val random = Random(SEED + index)
        file.outputStream().buffered(CHUNK).use { out ->
          var left = size
          while (left > 0) {
            val n = minOf(CHUNK.toLong(), left).toInt()
            random.nextBytes(chunk)
            out.write(chunk, 0, n)
            left -= n
          }
        }
        file.setLastModified(System.currentTimeMillis())
        written += size
        index++
      }
    } catch (e: ZipTestFailure) {
      throw e
    } catch (e: Exception) {
      throw ZipTestFailure("No se pudo generar los datos de prueba: ${e.message ?: "error de disco"}")
    }
    val elapsed = SystemClock.elapsedRealtime() - start
    return PayloadReport(
      filesCount = dir.listFiles()?.count { it.isFile } ?: 0,
      totalBytes = target,
      elapsedMs = elapsed,
      freeBefore = freeBefore,
      freeAfter = freeBytes(activity.filesDir)
    )
  }

  /**
   * Packs the payload into `cacheDir/export/zip-test.zip` in STORED mode.
   * Per entry it does a first streaming pass (CRC32 + sha256) and a second
   * pass writing the bytes, so memory stays flat. Returns the peak Java
   * heap sampled during the run.
   */
  fun buildZip(activity: Activity): ZipReport {
    val dir = payloadDir(activity)
    val files = try {
      dir.listFiles { file -> file.isFile }?.sortedBy { it.name }.orEmpty()
    } catch (e: Exception) {
      throw ZipTestFailure("No se pudo leer los datos de prueba: ${e.message ?: "error de disco"}")
    }
    if (files.isEmpty()) {
      throw ZipTestFailure("Primero generá los datos con «Generar datos (4,5 GB)»")
    }
    val payloadBytes = files.sumOf { it.length() }
    val out = zipFile(activity)
    val freeBefore = freeBytes(activity.cacheDir)
    val required = payloadBytes + 256L * 1024 * 1024
    if (freeBefore < required) {
      throw ZipTestFailure(
        "Espacio insuficiente: se necesitan ${formatGb(required)} GB libres " +
          "para armar el zip de ${formatGb(payloadBytes)} GB, " +
          "hay ${formatGb(freeBefore)} GB libres"
      )
    }
    val start = SystemClock.elapsedRealtime()
    var peakHeap = heapUsed()
    fun sampleHeap() {
      val used = heapUsed()
      if (used > peakHeap) peakHeap = used
    }
    try {
      out.parentFile?.mkdirs()
      val chunk = ByteArray(CHUNK)
      val manifest = StringBuilder()
      data class Prepared(val file: File, val crc: Long, val sha: String, val size: Long)
      val prepared = ArrayList<Prepared>(files.size)
      for (file in files) {
        val crc32 = CRC32()
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(CHUNK).use { input ->
          while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            crc32.update(chunk, 0, n)
            digest.update(chunk, 0, n)
            sampleHeap()
          }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it) }
        prepared.add(Prepared(file, crc32.value, sha, file.length()))
        manifest.append(sha).append("  data/").append(file.name).append("\n")
      }
      val manifestBytes = manifest.toString().toByteArray(Charsets.UTF_8)
      val manifestCrc = CRC32()
      manifestCrc.update(manifestBytes)
      ZipOutputStream(out.outputStream().buffered(CHUNK)).use { zip ->
        for (entry in prepared) {
          val zipEntry = ZipEntry("data/${entry.file.name}").apply {
            method = ZipEntry.STORED
            size = entry.size
            compressedSize = entry.size
            crc = entry.crc
            time = entry.file.lastModified()
          }
          zip.putNextEntry(zipEntry)
          entry.file.inputStream().buffered(CHUNK).use { input ->
            while (true) {
              val n = input.read(chunk)
              if (n < 0) break
              zip.write(chunk, 0, n)
              sampleHeap()
            }
          }
          zip.closeEntry()
        }
        val manifestEntry = ZipEntry(MANIFEST_NAME).apply {
          method = ZipEntry.STORED
          size = manifestBytes.size.toLong()
          compressedSize = manifestBytes.size.toLong()
          crc = manifestCrc.value
          time = System.currentTimeMillis()
        }
        zip.putNextEntry(manifestEntry)
        zip.write(manifestBytes)
        zip.closeEntry()
        zip.finish()
      }
      sampleHeap()
    } catch (e: ZipTestFailure) {
      throw e
    } catch (e: Exception) {
      throw ZipTestFailure("No se pudo armar el zip: ${e.message ?: "error de disco"}")
    }
    val elapsed = SystemClock.elapsedRealtime() - start
    return ZipReport(
      entries = files.size,
      zipBytes = out.length(),
      elapsedMs = elapsed,
      peakHeapBytes = peakHeap,
      freeBefore = freeBefore,
      freeAfter = freeBytes(activity.cacheDir),
      path = out.absolutePath
    )
  }

  /** Streams the test zip to the user-picked [uri] (SAF). */
  fun copyZipToUri(activity: Activity, uri: Uri): CopyReport {
    val zip = zipFile(activity)
    if (!zip.exists() || zip.length() == 0L) {
      throw ZipTestFailure("Primero armá el zip con «Armar zip»")
    }
    val start = SystemClock.elapsedRealtime()
    var bytes = 0L
    try {
      val output = activity.contentResolver.openOutputStream(uri)
        ?: throw ZipTestFailure("No se pudo abrir el destino elegido")
      output.buffered(CHUNK).use { out ->
        zip.inputStream().buffered(CHUNK).use { input ->
          val chunk = ByteArray(CHUNK)
          while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            out.write(chunk, 0, n)
            bytes += n
          }
          out.flush()
        }
      }
    } catch (e: ZipTestFailure) {
      throw e
    } catch (e: Exception) {
      throw ZipTestFailure("No se pudo guardar el zip: ${e.message ?: "error de escritura"}")
    }
    return CopyReport(bytesWritten = bytes, elapsedMs = SystemClock.elapsedRealtime() - start)
  }

  /** Deletes `filesDir/zip-test/` and the temp zip. */
  fun deleteTestData(activity: Activity): DeleteReport {
    var count = 0
    var freed = 0L
    try {
      val dir = payloadDir(activity)
      if (dir.exists()) {
        dir.walkTopDown().filter { it.isFile }.forEach { file ->
          freed += file.length()
          if (file.delete()) count++
        }
        dir.deleteRecursively()
      }
      val zip = zipFile(activity)
      if (zip.exists()) {
        freed += zip.length()
        if (zip.delete()) count++
      }
    } catch (e: Exception) {
      throw ZipTestFailure("No se pudo borrar los datos de prueba: ${e.message ?: "error de disco"}")
    }
    return DeleteReport(deletedFiles = count, freedBytes = freed)
  }
}
