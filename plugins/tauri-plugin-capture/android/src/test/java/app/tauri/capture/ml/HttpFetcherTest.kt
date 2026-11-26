package app.tauri.capture.ml

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * R3-004: [UrlConnectionFetcher] redirect/disconnect behavior (JVM, no
 * network). Fake [HttpURLConnection] hops stand in for HTTP: every
 * redirect hop must be disconnected before continuing, and the final
 * connection must be released when the returned [HttpBody] is closed.
 */
class HttpFetcherTest {

  private class FakeConnection(
    url: URL,
    private val code: Int,
    private val location: String? = null,
    private val payload: ByteArray = ByteArray(0)
  ) : HttpURLConnection(url) {
    var disconnected = false

    override fun connect() {
      // No-op: nothing to connect for a fake hop.
    }

    override fun disconnect() {
      disconnected = true
    }

    override fun usingProxy(): Boolean = false

    override fun getResponseCode(): Int = code

    override fun getHeaderField(name: String): String? = when (name) {
      "Location" -> location
      else -> null
    }

    override fun getContentLengthLong(): Long = payload.size.toLong()

    override fun getInputStream(): InputStream = ByteArrayInputStream(payload)
  }

  @Test
  fun `redirect hops are disconnected and the final body release disconnects`() {
    val first = FakeConnection(URL("https://example.com/a"), 302, "https://example.com/b")
    val bytes = "hello".toByteArray()
    val second = FakeConnection(URL("https://example.com/b"), 200, payload = bytes)
    val fetcher = UrlConnectionFetcher(
      connectionFactory = { url ->
        when (url.toString()) {
          "https://example.com/a" -> first
          "https://example.com/b" -> second
          else -> throw IOException("unexpected url $url")
        }
      }
    )
    val body = fetcher.open("https://example.com/a", 0)
    assertEquals(200, body.statusCode)
    assertTrue("redirect hop must be disconnected before continuing", first.disconnected)
    assertFalse("final connection must stay open until the body is closed", second.disconnected)
    assertArrayEquals(bytes, body.stream.readBytes())
    body.close()
    assertTrue("closing the body must release the final connection", second.disconnected)
  }

  @Test
  fun `redirect to non-https fails and disconnects the hop`() {
    val first = FakeConnection(URL("https://example.com/a"), 302, "http://example.com/b")
    val fetcher = UrlConnectionFetcher(connectionFactory = { first })
    try {
      fetcher.open("https://example.com/a", 0)
      fail("expected IOException for a non-https redirect")
    } catch (e: IOException) {
      // Expected: refused before connecting anywhere else.
    }
    assertTrue("refused redirect hop must be disconnected", first.disconnected)
  }
}
