package nl.tippie.cloudhub

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import nl.tippie.cloudhub.net.ApiError
import nl.tippie.cloudhub.net.AuthStatus
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CloudHubClient
import nl.tippie.cloudhub.net.InMemoryCookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import nl.tippie.cloudhub.net.ServerProbe
import nl.tippie.cloudhub.net.ServerProbe.Result
import nl.tippie.cloudhub.net.UntrustedCertificate
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The setup screen's search for a CloudHub behind what was typed.
 *
 * The case it was written for: a home server on plain http, reached over
 * Tailscale, typed as 100.101.102.103:8080 -- and answered with "Unable to parse
 * TLS packet header", because the app had put https:// in front.
 */
class ServerProbeTest {

    /** What a TLS client makes of a plain-http server's answer, on Android. */
    private val notTls = SSLException("Unable to parse TLS packet header")
    private val cloudHub = AuthStatus(csrfToken = "a".repeat(64))

    /** A server whose answer depends on the URL, and a record of the URLs asked. */
    private class Fake(val answer: (String) -> AuthStatus) {
        val asked = mutableListOf<String>()
        fun find(typed: String) = runBlocking { ServerProbe.find(typed) { url -> asked += url; answer(url) } }
    }

    private fun httpOnly(failure: Exception) = Fake { url -> if (url.startsWith("https")) throw failure else cloudHub }

    /* ---- finding it --------------------------------------------------- */

    @Test fun `an address typed bare is tried over https, and kept so when it answers`() {
        val server = Fake { cloudHub }
        assertEquals(Result.Found("https://files.example.com"), server.find("files.example.com"))
        assertEquals(listOf("https://files.example.com"), server.asked)
    }

    @Test fun `a home server that speaks only http is found from its bare address`() {
        val server = httpOnly(notTls)
        assertEquals(Result.Found("http://100.101.102.103:8080"), server.find("100.101.102.103:8080"))
        assertEquals(listOf("https://100.101.102.103:8080", "http://100.101.102.103:8080"), server.asked)
    }

    @Test fun `so is one with nothing on the https port`() {
        val server = httpOnly(ConnectException("Failed to connect to /192.168.1.10:443"))
        assertEquals(Result.Found("http://192.168.1.10"), server.find("192.168.1.10"))
    }

    @Test fun `and one in a folder, or by a LAN or tailnet name`() {
        assertEquals(Result.Found("http://nas.local:8080/cloudhub"), httpOnly(notTls).find("nas.local:8080/cloudhub"))
        assertEquals(Result.Found("http://nas.tail1234.ts.net:8080"), httpOnly(notTls).find("nas.tail1234.ts.net:8080"))
        assertEquals(Result.Found("http://nas"), httpOnly(notTls).find("nas"))
    }

    @Test fun `http typed is used as typed`() {
        val server = Fake { cloudHub }
        assertEquals(Result.Found("http://100.101.102.103:8080"), server.find("http://100.101.102.103:8080"))
        assertEquals(1, server.asked.size)
    }

    /* ---- not dropping to http ------------------------------------------- */

    @Test fun `a public server is never tried over http unasked, but the answer says how`() {
        val server = httpOnly(notTls)
        val result = assertIs<Result.Failed>(server.find("files.example.com:8080"))
        assertEquals(listOf("https://files.example.com:8080"), server.asked, "the password would cross the internet in the clear")
        assertTrue("type http:// in front" in result.message, result.message)
        assertTrue("files.example.com:8080" in result.message, result.message)
    }

    @Test fun `nor is any server when https was typed`() {
        val server = httpOnly(notTls)
        val result = assertIs<Result.Failed>(server.find("https://100.101.102.103:8080"))
        assertEquals(1, server.asked.size)
        assertTrue("http://" in result.message, result.message)
    }

    @Test fun `a certificate this device does not trust is a question, not a reason to drop to http`() {
        val certificate = UntrustedCertificate("AB:CD", "CN=nas", "CN=nas", "self-signed")
        val server = httpOnly(SSLHandshakeException("handshake failed").apply { initCause(certificate) })
        assertEquals(Result.Untrusted(certificate), server.find("100.101.102.103:8443"))
        assertEquals(1, server.asked.size)
    }

    @Test fun `nor is a certificate made out to another name`() {
        val server = httpOnly(SSLPeerUnverifiedException("Hostname nas not verified"))
        val result = assertIs<Result.Failed>(server.find("nas:8443"))
        assertEquals(1, server.asked.size)
        assertTrue("certificate is not for nas" in result.message, result.message)
    }

    @Test fun `a timeout is not followed by a second one`() {
        val server = httpOnly(SocketTimeoutException("connect timed out"))
        val result = assertIs<Result.Failed>(server.find("100.101.102.103:8080"))
        assertEquals(1, server.asked.size)
        assertTrue("did not answer in time" in result.message, result.message)
    }

    /* ---- only a CloudHub counts ------------------------------------------ */

    @Test fun `another web server on that port is not taken for a CloudHub`() {
        // Its 404 page: an error, but not in CloudHub's words.
        val page = Fake { throw ApiError(404, "HTTP_404", "That file or folder no longer exists.") }
        assertTrue("not a CloudHub server" in assertIs<Result.Failed>(page.find("https://files.example.com")).message)
        // Its home page: not JSON at all.
        val html = Fake { throw SerializationException("Unexpected JSON token at offset 0") }
        assertTrue("not a CloudHub server" in assertIs<Result.Failed>(html.find("files.example.com")).message)
        // Some other JSON API: it decodes, with no token in it.
        val json = Fake { AuthStatus() }
        assertTrue("not a CloudHub server" in assertIs<Result.Failed>(json.find("files.example.com")).message)
    }

    @Test fun `over http too, and that is what is said`() {
        val server = Fake { url -> if (url.startsWith("https")) throw notTls else AuthStatus() }
        val result = assertIs<Result.Failed>(server.find("192.168.1.10:8080"))
        assertEquals(2, server.asked.size)
        assertTrue("Something answered at http://192.168.1.10:8080" in result.message, result.message)
    }

    @Test fun `a refusal in CloudHub's own words is a CloudHub`() {
        val server = Fake { throw ApiError(429, "RATE_LIMITED", "Too many requests") }
        assertEquals(Result.Found("https://files.example.com"), server.find("files.example.com"))
    }

    /* ---- saying why ------------------------------------------------------- */

    @Test fun `failures are put in words a person can act on`() {
        val unknown = assertIs<Result.Failed>(httpOnly(UnknownHostException("nas.example.com")).find("nas.example.com"))
        assertTrue("No server called nas.example.com was found" in unknown.message, unknown.message)
        val refused = assertIs<Result.Failed>(Fake { throw ConnectException("refused") }.find("files.example.com:9000"))
        assertTrue("Nothing answered at files.example.com:9000" in refused.message, refused.message)
        assertEquals(Result.Failed("Enter a server address."), Fake { cloudHub }.find("   "))
    }

    /* ---- over a real socket ------------------------------------------------ */

    /**
     * A plain-http server, answering a TLS handshake as one does: with an
     * HTTP 400, which the TLS client cannot read as TLS.
     */
    private class PlainHttpServer(private val body: String) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val pool = Executors.newCachedThreadPool()
        val port get() = socket.localPort
        val asked = ConcurrentLinkedQueue<String>()

        init {
            pool.execute {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    pool.execute { answer(client) }
                }
            }
        }

        private fun answer(client: Socket) = client.use {
            val input = client.getInputStream()
            val out = client.getOutputStream()
            val first = input.read()
            if (first == 0x16) {
                asked += "tls"
                out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val reader = input.bufferedReader()
            val requestLine = first.toChar() + reader.readLine().orEmpty()
            while (reader.readLine()?.isNotEmpty() == true) Unit
            asked += requestLine.split(' ').getOrElse(1) { "" }
            val bytes = body.toByteArray()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray())
            out.write(bytes)
            out.flush()
        }

        override fun close() {
            socket.close()
            pool.shutdownNow()
        }
    }

    private fun api() = CloudHubApi(
        "http://127.0.0.1/",
        CloudHubClient(InMemoryCookieStore(), object : PinnedCertificates {
            override fun isPinned(fingerprint: String) = false
        }),
    )

    @Test fun `a plain-http CloudHub is found from its bare address, over a real socket`() = runBlocking {
        PlainHttpServer("""{"authenticated":false,"user":null,"csrfToken":"${"c".repeat(64)}"}""").use { server ->
            val api = api()
            val result = ServerProbe.find("127.0.0.1:${server.port}") { url -> api.baseUrl = url; api.status() }
            assertEquals(Result.Found("http://127.0.0.1:${server.port}"), result)
            assertEquals("tls", server.asked.first(), "https was not tried first")
            assertTrue(server.asked.last().contains("route=%2Fapi%2Fauth%2Fstatus"), server.asked.toString())
        }
    }

    @Test fun `and a plain-http server that is not one is not, over a real socket`() = runBlocking {
        PlainHttpServer("""{"status":"ok"}""").use { server ->
            val api = api()
            val result = ServerProbe.find("127.0.0.1:${server.port}") { url -> api.baseUrl = url; api.status() }
            val failed = assertIs<Result.Failed>(result)
            assertTrue("not a CloudHub server" in failed.message, failed.message)
        }
    }
}
