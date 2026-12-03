package nl.tippie.cloudhub

import coil.network.HttpException
import kotlinx.serialization.json.Json
import nl.tippie.cloudhub.net.ServerConfigInfo
import nl.tippie.cloudhub.ui.PhotoThumbnails
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What a photo tile does when the server sends no thumbnail.
 *
 * Every rule here exists because of one picture: a grid of file icons over
 * photos the viewer opened at once. The server refuses a thumbnail for a photo
 * over its decode limit (422) or in a format it cannot read (415); the tile
 * gave up, the viewer, asking for the photo itself, did not.
 */
class PhotoThumbnailsTest {

    @Before
    fun fresh() = PhotoThumbnails.reset()

    private fun http(code: Int) = HttpException(
        Response.Builder()
            .request(Request.Builder().url("https://cloud.example/api/thumbnail?path=/a.jpg").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("status $code")
            .build(),
    )

    /* ---- asking again ---------------------------------------------------- */

    @Test
    fun `a refusal the server will repeat is not asked again`() {
        // Remembered on the server: asking again gets the same answer.
        for (code in listOf(400, 401, 403, 404, 415, 422, 500)) {
            assertFalse(PhotoThumbnails.isTransient(http(code)), "$code was asked again")
        }
    }

    @Test
    fun `a failure that may pass is`() {
        for (code in listOf(408, 429, 502, 503, 504)) {
            assertTrue(PhotoThumbnails.isTransient(http(code)), "$code was not asked again")
        }
        assertTrue(PhotoThumbnails.isTransient(SocketTimeoutException("timeout")))
        assertTrue(PhotoThumbnails.isTransient(UnknownHostException("cloud.example")))
        assertTrue(PhotoThumbnails.isTransient(IOException("unexpected end of stream")))
    }

    @Test
    fun `a picture that arrived but would not decode is not asked for again`() {
        // Asking again downloads the same bytes to fail on them again.
        assertFalse(PhotoThumbnails.isTransient(IllegalStateException("BitmapFactory returned a null bitmap")))
    }

    @Test
    fun `asking again waits, and not for long`() {
        assertEquals(1_500L, PhotoThumbnails.retryDelayMs(0))
        assertEquals(4_000L, PhotoThumbnails.retryDelayMs(1))
        val total = (0 until PhotoThumbnails.RETRIES).sumOf { PhotoThumbnails.retryDelayMs(it) }
        assertTrue(total <= 10_000L, "a tile waits ${total}ms before it tries the photo")
    }

    /* ---- the photo itself ------------------------------------------------ */

    @Test
    fun `a thumbnail the server will not make sends the tile to the photo`() {
        assertTrue(PhotoThumbnails.fromOriginal(http(422)), "over the server's decode limit")
        assertTrue(PhotoThumbnails.fromOriginal(http(415)), "a format the server cannot read")
        assertTrue(PhotoThumbnails.fromOriginal(http(500)))
        assertTrue(PhotoThumbnails.fromOriginal(IllegalStateException("not a picture")), "a thumbnail that would not decode")
    }

    @Test
    fun `a thumbnail that could not be fetched does not`() {
        // A poor connection: photos of several megabytes in place of 30 KB
        // thumbnails would make it worse. The retries, then the icon.
        assertFalse(PhotoThumbnails.fromOriginal(SocketTimeoutException("timeout")))
        assertFalse(PhotoThumbnails.fromOriginal(UnknownHostException("cloud.example")))
        for (code in listOf(408, 429, 502, 503, 504)) {
            assertFalse(PhotoThumbnails.fromOriginal(http(code)), "$code")
        }
    }

    @Test
    fun `nor does one the photo would be refused like`() {
        // Signed out, not allowed, gone: fetching a 50 MB photo to be told the same.
        for (code in listOf(401, 403, 404)) {
            assertFalse(PhotoThumbnails.fromOriginal(http(code)), "$code")
        }
        // A type the server makes no thumbnails of: an SVG, which no decoder
        // here reads either.
        assertFalse(PhotoThumbnails.fromOriginal(http(400)))
    }

    @Test
    fun `a refused thumbnail is not asked for again while the app is open`() {
        val url = "https://cloud.example/api/thumbnail?path=/Pictures/pano.jpg&v=1"
        assertFalse(PhotoThumbnails.refused(url))
        PhotoThumbnails.markRefused(url)
        assertTrue(PhotoThumbnails.refused(url))
        assertFalse(PhotoThumbnails.refused(url.replace("v=1", "v=2")), "a replaced photo is asked for afresh")
    }

    @Test
    fun `the refusals remembered are bounded, the oldest forgotten first`() {
        PhotoThumbnails.markRefused("u-first")
        PhotoThumbnails.markRefused("u-second")
        for (i in 0 until 510) PhotoThumbnails.markRefused("u-$i")
        // Seen again: now the most recent, so it outlives the one after it.
        PhotoThumbnails.markRefused("u-first")
        PhotoThumbnails.markRefused("u-one-more")
        assertTrue(PhotoThumbnails.refused("u-first"))
        assertFalse(PhotoThumbnails.refused("u-second"))
        assertTrue(PhotoThumbnails.refused("u-509"))
        assertTrue(PhotoThumbnails.refused("u-one-more"))
    }

    /* ---- handing the picture to the server -------------------------------- */

    @Test
    fun `a photo's picture is offered once per listing`() {
        assertTrue(PhotoThumbnails.mayContribute("photo:/Pictures/pano.jpg|v1"))
        assertFalse(PhotoThumbnails.mayContribute("photo:/Pictures/pano.jpg|v1"), "not again while the tile scrolls")
        assertTrue(PhotoThumbnails.mayContribute("photo:/Pictures/other.avif|v1"))
        PhotoThumbnails.forgetContributions()
        assertTrue(PhotoThumbnails.mayContribute("photo:/Pictures/pano.jpg|v1"), "listed again: the server may have lost it")
    }

    @Test
    fun `only a server that says it keeps photo thumbnails is offered one`() {
        // A server before 5.4.1 keeps video frames only and refuses a photo's:
        // its config does not have the flag, and nothing is sent to it.
        val json = Json { ignoreUnknownKeys = true }
        val before = json.decodeFromString<ServerConfigInfo>("""{"thumbnailFormat":2,"videoThumbnails":"clients"}""")
        assertFalse(before.clientPhotoThumbnails)
        val now = json.decodeFromString<ServerConfigInfo>("""{"thumbnailFormat":2,"clientPhotoThumbnails":true}""")
        assertTrue(now.clientPhotoThumbnails)
    }

    @Test
    fun `a thumbnail is no bigger than the server makes its own`() {
        assertTrue(PhotoThumbnails.MAX_EDGE_PX <= 1280, "the server refuses anything over 1280px")
        assertEquals(512, PhotoThumbnails.MAX_EDGE_PX)
    }
}
