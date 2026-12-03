package nl.tippie.cloudhub

import nl.tippie.cloudhub.data.ServerAddress
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CloudHubClient
import nl.tippie.cloudhub.net.FileEntry
import nl.tippie.cloudhub.net.InMemoryCookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import nl.tippie.cloudhub.net.thumbnailVersion
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a request URL is built.
 *
 * These need no server, so they run on every build -- which is the point. The
 * bug they exist to catch only appeared on a subdirectory install, and the
 * live suite was pointed at a root install where it could not show up:
 *
 *   the app asked for /Cloud%20File%20Hub without a trailing slash;
 *   the web server answered 301 to add one;
 *   OkHttp follows a 301 by re-sending as a GET with the body dropped;
 *   the query survived, so route=/api/auth/login arrived as a GET;
 *   nothing matches GET /api/auth/login, so the reply was
 *   "API endpoint not found" -- naming an endpoint that exists.
 *
 * Every write broke that way, not just login: uploads are PUTs and deletes are
 * DELETEs, and 301 converts those to GET too.
 */
class UrlBuildingTest {

    private fun apiFor(baseUrl: String) = CloudHubApi(
        baseUrl,
        CloudHubClient(InMemoryCookieStore(), object : PinnedCertificates {
            override fun isPinned(fingerprint: String) = false
        }),
    )

    @Test fun `a subdirectory install addresses the front controller, not the directory`() {
        val url = apiFor("http://host:8000/Cloud%20File%20Hub").url("/api/auth/login")
        assertEquals("/Cloud%20File%20Hub/", url.encodedPath,
            "without the trailing slash the server redirects and the POST becomes a GET")
        assertEquals("/api/auth/login", url.queryParameter("route"))
    }

    @Test fun `a bare origin does not gain a doubled slash`() {
        val url = apiFor("http://host:8000").url("/api/files/list")
        assertEquals("/", url.encodedPath, "addPathSegment would have produced //")
    }

    @Test fun `a base that already ends in a slash is left alone`() {
        assertEquals("/sub/", apiFor("http://host/sub/").url("/api/files/list").encodedPath)
    }

    @Test fun `every url the app builds carries the trailing slash`() {
        val api = apiFor("http://host:8000/Cloud%20File%20Hub")
        // Thumbnails, streaming, downloads and preview all go through url(),
        // so one fix covers them -- but prove it rather than assume it.
        for (url in listOf(
            api.streamUrl("/a.mp4"),
            api.downloadUrl("/a.bin"),
            api.previewUrl("/a.png"),
            api.subtitleUrl("/a.en.srt"),
            api.url("/api/uploads/chunk", "id" to "x"),
        )) {
            assertTrue(url.encodedPath.endsWith("/"), "$url does not address the front controller")
        }
    }

    private val beach = FileEntry(
        name = "beach.jpg", path = "/Photos/beach.jpg", isDirectory = false,
        size = 48_213, modified = "2026-10-24T21:14:19+00:00",
    )

    @Test fun `a thumbnail url carries the photo's time and size, and the server's format once known`() {
        val api = apiFor("http://host:8000")
        val before = api.thumbnailUrl(beach)
        assertEquals("/api/thumbnail", before.queryParameter("route"))
        assertEquals("/Photos/beach.jpg", before.queryParameter("path"))
        assertEquals("2026-10-24T21:14:19+00:00-48213", before.queryParameter("v"))
        assertNull(before.queryParameter("t"), "no format is claimed before the server has said one")

        api.thumbnailFormat = 2
        assertEquals("2", api.thumbnailUrl(beach).queryParameter("t"))
    }

    @Test fun `a photo replaced within the second it arrived still gets a new thumbnail url`() {
        // Times are whole seconds: the same time, a different photo. The same
        // URL would keep the old picture in caches that hold it for a year.
        val api = apiFor("http://host:8000")
        assertNotEquals(api.thumbnailUrl(beach), api.thumbnailUrl(beach.copy(size = 51_007)))
        assertEquals(api.thumbnailUrl(beach), api.thumbnailUrl(beach.copy()), "while the same file keeps its URL")
    }

    @Test fun `the duplicates screen versions its thumbnails the same way`() {
        val url = apiFor("http://host").thumbnailUrlFor("/a.jpg", thumbnailVersion("1700000000", 99))
        assertEquals("1700000000-99", url.queryParameter("v"))
    }

    @Test fun `a subtitle is addressed by its own path`() {
        // Media3 is handed this as a string and fetches it itself, so the path
        // has to survive the round trip through the query intact -- spaces and
        // all, which is how subtitle files beside a film are usually named.
        val url = apiFor("http://host:8000").subtitleUrl("/Films/The Film.en.srt")
        assertEquals("/api/files/subtitle", url.queryParameter("route"))
        assertEquals("/Films/The Film.en.srt", url.queryParameter("path"))
    }

    @Test fun `extra query parameters survive alongside the route`() {
        val url = apiFor("http://host/sub").url("/api/files/list", "path" to "/Photos/a b")
        assertEquals("/api/files/list", url.queryParameter("route"))
        assertEquals("/Photos/a b", url.queryParameter("path"))
    }

    /* ---- the stored address ------------------------------------------- */

    @Test fun `a typed space and a typed percent-20 become the same address`() {
        assertEquals(
            ServerAddress.normalise("http://host:8000/Cloud File Hub"),
            ServerAddress.normalise("http://host:8000/Cloud%20File%20Hub"),
        )
    }

    @Test fun `the usual ways of typing one server all agree`() {
        val expected = "https://files.example.com"
        for (typed in listOf(
            "files.example.com",
            "https://files.example.com",
            "https://files.example.com/",
            "https://files.example.com/index.php",
            "  files.example.com  ",
        )) {
            assertEquals(expected, ServerAddress.normalise(typed), "typed as: $typed")
        }
    }

    @Test fun `nothing usable returns nothing`() {
        assertNull(ServerAddress.normalise(null))
        assertNull(ServerAddress.normalise("   "))
    }

    @Test fun `plain http is recognised so its cost can be stated`() {
        assertTrue(ServerAddress.isInsecure("http://192.168.1.10:8000"))
        assertTrue(!ServerAddress.isInsecure("https://files.example.com"))
    }

    @Test fun `a typed scheme is told from one the app added`() {
        assertTrue(ServerAddress.hasScheme("http://100.101.102.103:8080"))
        assertTrue(ServerAddress.hasScheme("  HTTPS://files.example.com"))
        assertTrue(!ServerAddress.hasScheme("100.101.102.103:8080"))
        assertTrue(!ServerAddress.hasScheme("files.example.com/https://"))
        assertEquals("http://100.101.102.103:8080/cloud", ServerAddress.plainHttp("https://100.101.102.103:8080/cloud"))
    }

    @Test fun `addresses on a LAN, a VPN or a tailnet are private`() {
        for (host in listOf(
            "100.101.102.103", "100.64.0.1", "100.127.255.254",        // Tailscale, and carrier-grade NAT
            "10.0.0.5", "172.16.0.1", "172.31.255.1", "192.168.1.10", "169.254.10.1", "127.0.0.1",
            "::1", "fd7a:115c:a1e0::1", "fc00::1", "fe80::1", "[fd7a:115c:a1e0::1]",
            "localhost", "nas", "NAS.local", "box.lan", "server.home.arpa", "files.internal",
            "nas.tail1234.ts.net", "nas.ts.net.",
        )) assertTrue(ServerAddress.isPrivate(host), host)
    }

    @Test fun `addresses on the internet are not`() {
        for (host in listOf(
            "8.8.8.8", "100.63.255.255", "100.128.0.1", "172.15.0.1", "172.32.0.1", "192.169.0.1",
            "2001:db8::1", "2a00:1450::200e",
            "files.example.com", "192.168.1.10.example.com", "local.example.com", "ts.net.example.com",
            "1.2.3", "300.1.1.1", "",
        )) assertTrue(!ServerAddress.isPrivate(host), host)
    }
}
