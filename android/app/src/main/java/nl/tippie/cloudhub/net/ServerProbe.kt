package nl.tippie.cloudhub.net

import kotlinx.serialization.SerializationException
import nl.tippie.cloudhub.data.ServerAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Finding the CloudHub behind the address typed on the setup screen.
 *
 * An address typed without a scheme is tried over https, and a CloudHub that
 * speaks only plain http -- a home server, reached over the LAN or Tailscale
 * -- answered that with "Unable to parse TLS packet header": true, and no
 * help to anyone, since the fix was to type http:// in front.
 *
 * Now, for an address on a private network ([ServerAddress.isPrivate]) typed
 * without a scheme, an https that found nothing speaking TLS there is
 * followed by plain http. Anywhere else the answer says what to do instead
 * of doing it: a public server tried over http unasked would be sent the
 * password in the clear. And every failure is put in words a person can act
 * on, rather than the exception's.
 */
object ServerProbe {

    sealed interface Result {
        /** A CloudHub answers at [url]: the address to keep. */
        data class Found(val url: String) : Result

        /** It speaks https with a certificate this device does not trust: ask, then try again. */
        data class Untrusted(val certificate: UntrustedCertificate) : Result

        /** No CloudHub found, and why. */
        data class Failed(val message: String) : Result
    }

    /**
     * Try what was [typed]. [status] asks the server at a URL for
     * /api/auth/status -- the one route that answers without a session.
     */
    suspend fun find(typed: String, status: suspend (url: String) -> AuthStatus): Result {
        val url = ServerAddress.normalise(typed) ?: return Result.Failed("Enter a server address.")
        val failure = attempt(url, status) ?: return Result.Found(url)
        untrusted(failure)?.let { return Result.Untrusted(it) }

        val host = url.toHttpUrlOrNull()?.host
        if (!ServerAddress.hasScheme(typed) && host != null && ServerAddress.isPrivate(host) && noTls(failure)) {
            val plain = ServerAddress.plainHttp(url)
            val second = attempt(plain, status) ?: return Result.Found(plain)
            // Something answered over http, and it was not a CloudHub: that
            // is the more useful of the two things to say.
            if (notCloudHub(second)) return Result.Failed(explain(second, plain))
        }
        return Result.Failed(explain(failure, url))
    }

    /** Null when a CloudHub answered at [url]; otherwise what went wrong. */
    private suspend fun attempt(url: String, status: suspend (String) -> AuthStatus): Throwable? =
        try {
            // Every CloudHub sends a token for its forms, signed in or not.
            // Any other JSON would decode as an AuthStatus with none.
            if (status(url).csrfToken.isBlank()) NotCloudHub() else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiError) {
            // A refusal in CloudHub's own words is still a CloudHub; a proxy's
            // or another web server's error page is not.
            if (isEnvelope(e)) null else e
        } catch (e: Exception) {
            e
        }

    /** What the setup screen shows for [e], which happened asking [url]. */
    internal fun explain(e: Throwable, url: String): String {
        val chain = causes(e)
        val parsed = url.toHttpUrlOrNull()
        val host = parsed?.host ?: url
        val where = parsed?.let { "${it.host}:${it.port}" } ?: url
        return when {
            notCloudHub(e) ->
                "Something answered at $url, but it is not a CloudHub server. " +
                    "Check the address and the port" + (if (parsed?.encodedPath.orEmpty().length > 1) ", and the folder." else ".")
            chain.any { it is UnknownHostException } ->
                "No server called $host was found. Check the spelling, and that this device is on " +
                    "the network or VPN the server is on."
            chain.any { it is SocketTimeoutException } ->
                "$where did not answer in time. Check the address and the port, and that this device " +
                    "can reach the server: the same Wi-Fi, or the VPN switched on."
            chain.any { it is ConnectException || it is NoRouteToHostException } ->
                "Nothing answered at $where. Check the port, and that CloudHub is running."
            chain.any { it is SSLPeerUnverifiedException } ->
                "The server's certificate is not for $host. Use the name the certificate was made for."
            chain.any { it is CertificateException } ->
                "The server's certificate could not be checked" +
                    (chain.firstNotNullOfOrNull { (it as? CertificateException)?.message }?.let { ": $it" } ?: ".")
            chain.any { it is SSLException } ->
                "Could not make a secure (https) connection to $where. If this server uses plain http, " +
                    "type http:// in front of the address. Your password then travels unencrypted, " +
                    "so only do that on a network you trust."
            else -> e.message?.takeIf { it.isNotBlank() } ?: "Could not reach that server."
        }
    }

    /** A CloudHub's error envelope, not one made up from a bare status code. */
    private fun isEnvelope(e: ApiError) = !e.code.startsWith("HTTP_") && e.code != "EMPTY"

    private fun notCloudHub(e: Throwable): Boolean =
        e is NotCloudHub || (e is ApiError && !isEnvelope(e)) || causes(e).any { it is SerializationException }

    /**
     * https found nothing there that speaks TLS: a plain-http server on that
     * port, or nothing on the https port at all. Never a certificate problem:
     * a server with one does speak https.
     */
    private fun noTls(e: Throwable): Boolean {
        val chain = causes(e)
        if (chain.any { it is CertificateException || it is SSLPeerUnverifiedException }) return false
        return chain.any { it is SSLException || it is ConnectException }
    }

    private fun untrusted(e: Throwable): UntrustedCertificate? =
        causes(e).filterIsInstance<UntrustedCertificate>().firstOrNull()

    /** [e], its causes, and what was suppressed along the way: OkHttp keeps one route's failure there. */
    private fun causes(e: Throwable): List<Throwable> {
        val seen = LinkedHashSet<Throwable>()
        fun walk(t: Throwable?) {
            if (t == null || !seen.add(t)) return
            walk(t.cause)
            t.suppressed.forEach(::walk)
        }
        walk(e)
        return seen.toList()
    }

    /** JSON, but not a CloudHub's. */
    private class NotCloudHub : Exception("Not a CloudHub server")
}
