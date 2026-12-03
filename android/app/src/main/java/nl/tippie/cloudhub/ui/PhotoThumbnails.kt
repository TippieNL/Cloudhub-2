package nl.tippie.cloudhub.ui

import coil.network.HttpException
import java.io.IOException

/**
 * What a photo's tile does when the server's thumbnail does not come.
 *
 * The server will not make every thumbnail. A photo over its decode limit --
 * 50 megapixels: a phone's 50 MP mode can be a hair over it (8160 x 6144), and
 * 108 and 200 MP modes and panoramas are well over -- is answered 422; one in
 * a format its GD cannot read, AVIF on most Debian and Ubuntu builds, or a
 * file whose content is not what its name says, 415. The answer is remembered
 * on the server, so it is the same every time, and the tile showed a file
 * icon for good while the viewer, which asks for the photo itself, showed it
 * at once.
 *
 * Such a tile now draws the photo itself, made thumbnail-sized as it is
 * decoded, and offers the picture to a server that will keep it (see
 * [nl.tippie.cloudhub.net.CloudHubApi.takesPhotoThumbnails]). A failure that
 * may pass -- a timeout, a busy server -- is asked again a couple of times,
 * and never sends the tile to the photo: on a poor connection, fetching
 * photos of several megabytes in place of 30 KB thumbnails is the last thing
 * that helps.
 */
object PhotoThumbnails {

    /** Asking again after a failure that may pass. */
    const val RETRIES = 2

    /** The longest edge of a thumbnail drawn from the photo: the size the server makes its own. */
    const val MAX_EDGE_PX = 512

    /** Quality for the WebP handed to the server, as it encodes its own. */
    const val QUALITY = 80

    /** The pause before asking again: a second and a half, then four. */
    fun retryDelayMs(attempt: Int): Long = if (attempt <= 0) 1_500L else 4_000L

    /** Worth asking again in a moment: the network, or a server too busy to answer now. */
    fun isTransient(e: Throwable): Boolean {
        val status = (e as? HttpException)?.response?.code
        return if (status != null) status == 408 || status == 429 || status in 502..504 else e is IOException
    }

    /**
     * Whether the photo itself is worth asking for after its thumbnail
     * failed: when the server refused to make one, not when it could not be
     * reached. Nor for the answers that would refuse the photo too -- signed
     * out, not allowed, no longer there -- or for a type the server makes no
     * thumbnails of at all (400: an SVG, which this app cannot draw either).
     */
    fun fromOriginal(e: Throwable): Boolean {
        if (isTransient(e)) return false
        val status = (e as? HttpException)?.response?.code
        return status != 400 && status != 401 && status != 403 && status != 404
    }

    /**
     * Thumbnail URLs the server refused while the app has been open, so a
     * tile scrolled back into view goes straight to the photo instead of
     * asking for the refusal again. The URL carries the file's version, so a
     * photo replaced under the same name is asked for afresh.
     */
    private const val REMEMBERED = 512
    private val refusedUrls = LinkedHashSet<String>()

    @Synchronized
    fun refused(url: String): Boolean = url in refusedUrls

    @Synchronized
    fun markRefused(url: String) {
        refusedUrls.remove(url)
        refusedUrls.add(url)
        while (refusedUrls.size > REMEMBERED) refusedUrls.remove(refusedUrls.first())
    }

    /**
     * Photos whose picture has been offered to the server since their folder
     * was listed, so a tile scrolling back into view does not offer it again.
     * The server's own "already have one" is the real guard; this saves the
     * request.
     */
    private val contributed = LinkedHashSet<String>()

    /** True the first time [key] is offered since the last [forgetContributions]. */
    @Synchronized
    fun mayContribute(key: String): Boolean {
        if (!contributed.add(key)) return false
        while (contributed.size > REMEMBERED) contributed.remove(contributed.first())
        return true
    }

    /** Called as a folder is listed, as [VideoThumbnails.forgetContributions] is. */
    @Synchronized
    fun forgetContributions() = contributed.clear()

    /** For tests: as a freshly opened app. */
    @Synchronized
    internal fun reset() {
        refusedUrls.clear()
        contributed.clear()
    }
}
