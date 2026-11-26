package app.tauri.capture.ml

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * T4 S4 resumable download transport (pure JVM, no Android imports).
 *
 * [open] issues one GET for [url], asking for bytes from [fromByte] with
 * a `Range` header when [fromByte] is positive. The caller inspects
 * [HttpBody.statusCode]: `206` continues the previous `.part` file, while
 * `200` means the server ignored the Range and the caller must discard
 * the `.part` and restart from zero. Anything else is a failure.
 */
fun interface HttpFetcher {
  @Throws(IOException::class)
  fun open(url: String, fromByte: Long): HttpBody
}

/**
 * T4 S4 one HTTP response: the status code, the byte count of this
 * response body ([contentLength], -1 when unknown), the full resource
 * length ([totalLength], -1 when unknown), and the body stream.
 */
class HttpBody(
  val statusCode: Int,
  val contentLength: Long,
  val totalLength: Long,
  val stream: InputStream
) : Closeable {
  override fun close() {
    try {
      stream.close()
    } catch (ignored: IOException) {
      // Best effort: the body is already fully read or abandoned.
    }
  }
}

/**
 * T4 S4 [HttpFetcher] over [HttpURLConnection] with a 30 s connect and
 * read timeout and `User-Agent: EntropIA`.
 *
 * Redirects are followed manually (up to [maxRedirects]) and only to
 * `https` targets: a redirect to any other scheme throws [IOException],
 * and so does a non-https initial URL. Every redirect hop is disconnected
 * before continuing (R3-004); the final connection is released when the
 * returned [HttpBody] is closed.
 *
 * @param connectionFactory opens each hop; the default opens a real URL
 * connection. Tests inject fakes to pin the disconnect behavior.
 */
class UrlConnectionFetcher(
  private val connectTimeoutMs: Int = 30_000,
  private val readTimeoutMs: Int = 30_000,
  private val maxRedirects: Int = 5,
  private val connectionFactory: (URL) -> HttpURLConnection = { url ->
    url.openConnection() as HttpURLConnection
  }
) : HttpFetcher {

  @Throws(IOException::class)
  override fun open(url: String, fromByte: Long): HttpBody {
    var current = URL(url)
    if (current.protocol != "https") throw IOException("refusing non-https url: $url")
    var redirects = 0
    while (true) {
      val connection = connectionFactory(current)
      try {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.setRequestProperty("User-Agent", "EntropIA")
        if (fromByte > 0) connection.setRequestProperty("Range", "bytes=$fromByte-")
        val status = connection.responseCode
        if (status in 300..399) {
          // R3-004: release the hop before following the redirect.
          connection.disconnect()
          if (redirects >= maxRedirects) throw IOException("too many redirects for $url")
          val location = connection.getHeaderField("Location")
            ?: throw IOException("redirect without Location for $url")
          val next = URL(current, location)
          if (next.protocol != "https") throw IOException("refusing redirect to non-https: $location")
          current = next
          redirects++
          continue
        }
        if (status >= 400) throw IOException("http $status for $url")
        val total = totalLength(connection, status, fromByte)
        val body = connection.inputStream
        // Disconnect with the stream: closing the body releases the connection.
        val guarded = object : InputStream() {
          override fun read(): Int = body.read()
          override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            body.read(buffer, offset, length)
          override fun close() {
            try {
              body.close()
            } finally {
              connection.disconnect()
            }
          }
        }
        return HttpBody(status, connection.contentLengthLong, total, guarded)
      } catch (e: IOException) {
        connection.disconnect()
        throw e
      }
    }
  }

  private fun totalLength(connection: HttpURLConnection, status: Int, fromByte: Long): Long {
    if (status == HttpURLConnection.HTTP_PARTIAL) {
      // e.g. "Content-Range: bytes 1024-2047/6788069".
      val range = connection.getHeaderField("Content-Range") ?: return -1L
      val slash = range.lastIndexOf('/')
      if (slash < 0) return -1L
      return range.substring(slash + 1).trim().toLongOrNull()?.takeIf { it >= 0 } ?: -1L
    }
    val length = connection.contentLengthLong
    return if (length >= 0) length else -1L
  }
}
