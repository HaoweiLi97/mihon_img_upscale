package tachiyomi.source.local.io

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class RemoteWebDavTest {
    private val loopback = InetAddress.getLoopbackAddress()
    private val serverCertificate = HeldCertificate.Builder()
        .addSubjectAlternativeName(TLS_HOST)
        .build()
    private val clientCertificates = HandshakeCertificates.Builder()
        .addTrustedCertificate(serverCertificate.certificate)
        .build()
    private val reader = RemoteWebDav(
        OkHttpClient.Builder()
            .dns(Dns { hostname -> if (hostname == TLS_HOST) listOf(loopback) else Dns.SYSTEM.lookup(hostname) })
            .sslSocketFactory(clientCertificates.sslSocketFactory(), clientCertificates.trustManager),
    )

    @Test
    fun `file reads follow a redirect to HTTPS without sending DAV credentials`() = runBlocking {
        httpServer().use { dav ->
            httpsServer().use { content ->
                dav.enqueue(redirect(content.tlsUrl("/page.jpg").toString()))
                dav.enqueue(redirect(content.tlsUrl("/archive.cbz").toString()))
                content.enqueue(body("page bytes"))
                content.enqueue(body("archive bytes"))
                val connection = connection(dav.url("/dav/"))

                assertEquals("page bytes", reader.open(connection, listOf("page.jpg")).readText())
                assertEquals("archive bytes", reader.download(connection, listOf("archive.cbz")).readText())

                repeat(2) {
                    assertEquals(AUTHORIZATION, dav.authorization())
                    assertNull(content.authorization())
                }
            }
        }
    }

    @Test
    fun `file reads keep DAV credentials on a same-origin redirect`() {
        httpServer().use { dav ->
            dav.enqueue(redirect("/dav/actual.jpg"))
            dav.enqueue(body("page bytes"))

            assertEquals("page bytes", reader.open(connection(dav.url("/dav/")), listOf("page.jpg")).readText())

            repeat(2) { assertEquals(AUTHORIZATION, dav.authorization()) }
        }
    }

    @Test
    fun `file reads do not follow a redirect from HTTPS to cleartext HTTP`() {
        httpsServer().use { dav ->
            httpServer().use { content ->
                dav.enqueue(redirect(content.url("/page.jpg").toString()))
                content.enqueue(body("unexpected cleartext bytes"))

                assertThrows<IOException> {
                    reader.open(connection(dav.tlsUrl("/dav/")), listOf("page.jpg")).close()
                }

                assertEquals(AUTHORIZATION, dav.authorization())
                assertEquals(0, content.requestCount)
            }
        }
    }

    @Test
    fun `archive reads seek using byte ranges across HTTPS redirects`() = runBlocking {
        httpServer().use { dav ->
            httpsServer().use { content ->
                repeat(2) { dav.enqueue(redirect(content.tlsUrl("/archive.cstr").toString())) }
                content.enqueue(partial("0-0/8", "a", etag = "\"version-1\""))
                content.enqueue(partial("5-7/8", "fgh", etag = "\"version-1\""))

                val connection = connection(dav.url("/dav/"))
                reader.openArchive(connection, listOf("archive.cstr")).use { archive ->
                    val data = ByteArray(8)
                    assertEquals(8L, archive.size)
                    assertEquals(3, archive.read(5, data, data.size))
                    assertEquals("fgh", data.decodeToString(endIndex = 3))
                    assertEquals(0, archive.read(8, data, data.size))
                }

                assertEquals("bytes=0-0", dav.takeHeaders()["Range"])
                assertEquals("bytes=5-7", dav.takeHeaders()["Range"])
                val initial = content.takeHeaders()
                val seek = content.takeHeaders()
                assertEquals("bytes=0-0", initial["Range"])
                assertEquals("bytes=5-7", seek["Range"])
                assertEquals("identity", seek["Accept-Encoding"])
                assertEquals("\"version-1\"", seek["If-Range"])
                assertNull(initial["Authorization"])
                assertNull(seek["Authorization"])
                assertEquals(2, content.requestCount)
            }
        }
    }

    @Test
    fun `CSTR bootstrap bytes are reused and only the uncached remainder is requested`() = runBlocking {
        httpServer().use { dav ->
            val prefix = "a".repeat(64 * 1024 - 2) + "bc"
            val etag = "\"version-1\""
            dav.enqueue(partial("0-65535/65540", prefix, etag))
            dav.enqueue(partial("65536-65537/65540", "de", etag))

            reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr"), probeBytes = 64 * 1024).use { archive ->
                val index = ByteArray(prefix.length)
                assertEquals(prefix.length, archive.read(0, index, index.size))
                assertArrayEquals(prefix.toByteArray(), index)
                assertEquals(1, dav.requestCount)

                val page = ByteArray(4)
                assertEquals(4, archive.read(65534, page, page.size))
                assertEquals("bcde", page.decodeToString())
            }

            assertEquals("bytes=0-65535", dav.takeHeaders()["Range"])
            val remainder = dav.takeHeaders()
            assertEquals("bytes=65536-65537", remainder["Range"])
            assertEquals(etag, remainder["If-Range"])
            assertEquals(2, dav.requestCount)
        }
    }

    @Test
    fun `CSTR bootstrap can be clipped at EOF and serve the entire small archive`() = runBlocking {
        httpServer().use { dav ->
            dav.enqueue(partial("0-7/8", "abcdefgh"))

            reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr"), probeBytes = 64 * 1024).use { archive ->
                val data = ByteArray(8)
                assertEquals(8L, archive.size)
                assertEquals(4, archive.read(4, data, data.size))
                assertEquals("efgh", data.decodeToString(endIndex = 4))
            }

            assertEquals("bytes=0-65535", dav.takeHeaders()["Range"])
            assertEquals(1, dav.requestCount)
        }
    }

    @Test
    fun `transient range failures retry exactly the requested bytes`() = runBlocking {
        httpServer().use { dav ->
            dav.enqueue(MockResponse.Builder().code(500).build())
            dav.enqueue(partial("0-0/8", "a", etag = "\"version-1\""))
            dav.enqueue(MockResponse.Builder().code(500).build())
            dav.enqueue(partial("5-7/8", "fgh", etag = "\"version-1\""))

            reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr")).use { archive ->
                val data = ByteArray(3)
                assertEquals(3, archive.read(5, data, data.size))
                assertEquals("fgh", data.decodeToString())
            }

            repeat(2) { assertEquals("bytes=0-0", dav.takeHeaders()["Range"]) }
            repeat(2) {
                val headers = dav.takeHeaders()
                assertEquals("bytes=5-7", headers["Range"])
                assertEquals("\"version-1\"", headers["If-Range"])
            }
        }
    }

    @Test
    fun `persistent range failures stop after five retries`() = runBlocking {
        httpServer().use { dav ->
            repeat(6) { dav.enqueue(MockResponse.Builder().code(500).build()) }
            val started = System.nanoTime()
            val error = assertThrows<IOException> {
                reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr")).close()
            }
            assertEquals("WebDAV server did not return a byte range (HTTP 500)", error.message)
            assertEquals(6, dav.requestCount)
            assertTrue(System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(10))
        }
    }

    @Test
    fun `archive opening rejects a full response to a byte range probe`() = runBlocking {
        httpServer().use { dav ->
            dav.enqueue(body("full archive"))

            val failure = assertThrows<IOException> {
                reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr")).close()
            }

            assertEquals("WebDAV server did not return a byte range (HTTP 200)", failure.message)
            assertEquals("bytes=0-0", dav.takeHeaders()["Range"])
        }
    }

    @Test
    fun `archive reads reject a different byte range or archive size`() = runBlocking {
        httpServer().use { dav ->
            dav.enqueue(partial("0-0/8", "a"))
            dav.enqueue(partial("3-4/8", "de"))
            dav.enqueue(partial("5-6/9", "fg"))

            reader.openArchive(connection(dav.url("/dav/")), listOf("archive.cstr")).use { archive ->
                val data = ByteArray(2)
                assertThrows<IOException> { archive.read(5, data, data.size) }
                val changed = assertThrows<IOException> { archive.read(5, data, data.size) }
                assertEquals("WebDAV archive changed while being read", changed.message)
                assertThrows<IOException> { archive.read(5, data, data.size) }
            }

            assertEquals(3, dav.requestCount)
        }
    }

    private fun httpServer() = MockWebServer().apply { start(loopback, 0) }

    private fun httpsServer() = MockWebServer().apply {
        val certificates = HandshakeCertificates.Builder().heldCertificate(serverCertificate).build()
        useHttps(certificates.sslSocketFactory())
        start(loopback, 0)
    }

    private fun MockWebServer.tlsUrl(path: String) = url(path).newBuilder().host(TLS_HOST).build()

    private fun MockWebServer.takeHeaders() = checkNotNull(takeRequest(1, TimeUnit.SECONDS)).headers

    private fun MockWebServer.authorization(): String? = takeHeaders()["Authorization"]

    private fun InputStream.readText() = bufferedReader().use { it.readText() }

    private fun connection(url: HttpUrl) = checkNotNull(
        RemoteComicConnection.create(RemoteComicProtocol.WebDav, url.toString(), "reader", "secret"),
    )

    private fun redirect(location: String) = MockResponse.Builder().code(302).addHeader("Location", location).build()

    private fun body(text: String) = MockResponse.Builder().body(text).build()

    private fun partial(range: String, text: String, etag: String? = null) = MockResponse.Builder()
        .code(206)
        .addHeader("Content-Range", "bytes $range")
        .apply { etag?.let { addHeader("ETag", it) } }
        .body(text)
        .build()

    companion object {
        private const val TLS_HOST = "download.test"
        private val AUTHORIZATION = Credentials.basic("reader", "secret")
    }
}
