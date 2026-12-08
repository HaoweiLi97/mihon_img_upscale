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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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

    private fun httpServer() = MockWebServer().apply { start(loopback, 0) }

    private fun httpsServer() = MockWebServer().apply {
        val certificates = HandshakeCertificates.Builder().heldCertificate(serverCertificate).build()
        useHttps(certificates.sslSocketFactory())
        start(loopback, 0)
    }

    private fun MockWebServer.tlsUrl(path: String) = url(path).newBuilder().host(TLS_HOST).build()

    private fun MockWebServer.authorization(): String? =
        checkNotNull(takeRequest(1, TimeUnit.SECONDS)).headers["Authorization"]

    private fun InputStream.readText() = bufferedReader().use { it.readText() }

    private fun connection(url: HttpUrl) = checkNotNull(
        RemoteComicConnection.create(RemoteComicProtocol.WebDav, url.toString(), "reader", "secret"),
    )

    private fun redirect(location: String) = MockResponse.Builder().code(302).addHeader("Location", location).build()

    private fun body(text: String) = MockResponse.Builder().body(text).build()

    companion object {
        private const val TLS_HOST = "download.test"
        private val AUTHORIZATION = Credentials.basic("reader", "secret")
    }
}
