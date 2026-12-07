package nl.tippie.cloudhub.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nl.tippie.cloudhub.net.CookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File

/**
 * Small, boring persistence.
 *
 * SharedPreferences rather than DataStore: everything here is read at startup
 * on a handful of keys, and DataStore's coroutine API would have to be awaited
 * from OkHttp's synchronous cookie jar -- a needless piece of bridging for a
 * few strings.
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("cloudhub", Context.MODE_PRIVATE)

    var serverUrl: String?
        get() = prefs.getString("server_url", null)
        set(value) = prefs.edit().putString("server_url", value).apply()

    /**
     * The last username, when the sign-in screen was asked to remember it.
     *
     * Only the name: the password is never stored. The session cookie already
     * survives a restart, so this is for the case where it has lapsed and the
     * form has to be filled in again.
     */
    var rememberedUsername: String?
        get() = prefs.getString("remembered_username", null)
        set(value) =
            if (value.isNullOrBlank()) prefs.edit().remove("remembered_username").apply()
            else prefs.edit().putString("remembered_username", value).apply()

    /**
     * Which theme to use: follow the system, or override it.
     *
     * Stored as the enum's own name so the value is readable in the
     * preferences file and survives reordering the enum.
     */
    var themeChoice: String?
        get() = prefs.getString("theme_choice", null)
        set(value) = prefs.edit().putString("theme_choice", value).apply()

    /** How many videos have a remembered position, for the settings screen. */
    fun rememberedPositionCount(): Int = readResumeMap().size

    /** Forget every remembered position. */
    fun forgetAllResumePositions() = prefs.edit().remove("resume_positions").apply()

    /**
     * Whether the notification permission has been asked for.
     *
     * Asked once. Android stops showing the dialog after two refusals anyway,
     * and re-prompting on every upload would be worse than not asking at all.
     */
    var notificationsAsked: Boolean
        get() = prefs.getBoolean("notifications_asked", false)
        set(value) = prefs.edit().putBoolean("notifications_asked", value).apply()

    /** Grid or list, remembered per install like the web app does. */
    var gridView: Boolean
        get() = prefs.getBoolean("grid_view", true)
        set(value) = prefs.edit().putBoolean("grid_view", value).apply()

    /**
     * How folders are sorted -- the Sort by choice -- remembered the same way.
     *
     * The enum's own name, like [themeChoice], so the file stays readable and
     * reordering the options cannot turn a saved Newest into Largest.
     */
    var sortChoice: String?
        get() = prefs.getString("sort_choice", null)
        set(value) = prefs.edit().putString("sort_choice", value).apply()

    /** How big the grid draws its cards: a PreviewSize's name, kept like the sort. */
    var previewSize: String?
        get() = prefs.getString("preview_size", null)
        set(value) = prefs.edit().putString("preview_size", value).apply()

    /**
     * The server's thumbnail format, as its config last said: in every
     * thumbnail URL, so a launch asks with the URLs the cache already holds
     * rather than different ones until the config arrives.
     */
    var thumbnailFormat: Int?
        get() = prefs.getInt("thumbnail_format", -1).takeIf { it >= 0 }
        set(value) =
            if (value == null) prefs.edit().remove("thumbnail_format").apply()
            else prefs.edit().putInt("thumbnail_format", value).apply()

    /**
     * Why the background thumbnail scan last stopped short, for Settings to
     * say; cleared by the next answer the server gives it.
     */
    var thumbnailScanError: String?
        get() = prefs.getString("thumbnail_scan_error", null)
        set(value) =
            if (value == null) prefs.edit().remove("thumbnail_scan_error").apply()
            else prefs.edit().putString("thumbnail_scan_error", value).apply()

    /**
     * The subtitle language last chosen, or null for none.
     *
     * A language rather than a file, for the same reason the web player stores
     * one: the next film's Dutch subtitles are a different file with a
     * different name, and somebody who wants subtitles wants them again.
     */
    var subtitleLanguage: String?
        get() = prefs.getString("subtitle_language", null)
        set(value) =
            if (value.isNullOrBlank()) prefs.edit().remove("subtitle_language").apply()
            else prefs.edit().putString("subtitle_language", value).apply()

    /* ---- where playback got to ------------------------------------------
     *
     * Kept as one string rather than a key per file, so the whole set can be
     * pruned in a single write and preferences cannot grow without limit as
     * more videos are watched.
     */
    fun resumePositionOf(path: String): Long = readResumeMap()[path] ?: 0L

    fun rememberResumePosition(path: String, positionMs: Long) {
        writeResumeMap(ResumePolicy.remembered(readResumeMap(), path, positionMs))
    }

    fun forgetResumePosition(path: String) = rememberResumePosition(path, 0L)

    private fun readResumeMap(): Map<String, Long> =
        runCatching {
            Json.decodeFromString<Map<String, Long>>(prefs.getString("resume_positions", null) ?: "{}")
        }.getOrDefault(emptyMap())

    private fun writeResumeMap(value: Map<String, Long>) {
        runCatching { prefs.edit().putString("resume_positions", Json.encodeToString(value)).apply() }
    }

    fun signOut() = prefs.edit().remove("cookies").apply()

    fun forgetServer() = prefs.edit().clear().apply()

    internal fun readCookies(): String? = prefs.getString("cookies", null)
    internal fun writeCookies(value: String) = prefs.edit().putString("cookies", value).apply()

    internal fun readPins(): Set<String> = prefs.getStringSet("cert_pins", emptySet()) ?: emptySet()
    internal fun addPin(fingerprint: String) =
        prefs.edit().putStringSet("cert_pins", readPins() + fingerprint).apply()
}

/**
 * The session cookie, kept across app restarts.
 *
 * Without persistence the app would ask for a password every time it was
 * opened. The server rotates the session periodically, so whatever arrives in
 * Set-Cookie replaces what is held -- there is nothing to keep in step by hand.
 */
class PersistentCookieStore(private val settings: Settings) : CookieStore {

    @Serializable private data class Stored(
        val host: String, val name: String, val value: String,
        val expiresAt: Long, val path: String, val secure: Boolean, val httpOnly: Boolean,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val cookies = mutableListOf<Stored>()

    init {
        settings.readCookies()?.let { raw ->
            runCatching { json.decodeFromString<List<Stored>>(raw) }
                .getOrNull()?.let { cookies.addAll(it) }
        }
    }

    @Synchronized override fun save(host: String, incoming: List<Cookie>) {
        for (cookie in incoming) {
            cookies.removeAll { it.host == host && it.name == cookie.name }
            // An expiry in the past is the server signing us out.
            if (cookie.expiresAt > System.currentTimeMillis()) {
                cookies.add(Stored(host, cookie.name, cookie.value, cookie.expiresAt,
                    cookie.path, cookie.secure, cookie.httpOnly))
            }
        }
        persist()
    }

    @Synchronized override fun load(host: String): List<Cookie> {
        val now = System.currentTimeMillis()
        if (cookies.removeAll { it.expiresAt <= now }) persist()
        return cookies.filter { it.host == host }.mapNotNull { stored ->
            runCatching {
                Cookie.Builder()
                    .name(stored.name).value(stored.value)
                    .domain(stored.host).path(stored.path)
                    .expiresAt(stored.expiresAt)
                    .apply { if (stored.secure) secure(); if (stored.httpOnly) httpOnly() }
                    .build()
            }.getOrNull()
        }
    }

    @Synchronized override fun clear() {
        cookies.clear()
        persist()
    }

    private fun persist() = settings.writeCookies(json.encodeToString(cookies.toList()))
}

/**
 * Certificates the user has explicitly accepted.
 *
 * Stored by fingerprint, never by host: accepting one certificate must not
 * become blanket trust for whatever that host presents next week.
 */
class CertificatePins(private val settings: Settings) : PinnedCertificates {
    override fun isPinned(fingerprint: String) = fingerprint in settings.readPins()
    fun trust(fingerprint: String) = settings.addPin(fingerprint)
}

/**
 * Turn a typed address into an origin.
 *
 * People type "files.example.com", "https://files.example.com/" and
 * ".../index.php" and mean the same server. Returns null when nothing usable
 * is left, so the caller can say so rather than failing later with a blank
 * screen.
 */
object ServerAddress {
    private val SCHEME = Regex("(?i)^https?://.*")

    fun normalise(input: String?): String? {
        if (input == null) return null
        var url = input.trim()
        if (url.isEmpty()) return null
        if (!hasScheme(url)) url = "https://$url"
        url = url.trimEnd('/')
        if (url.endsWith("/index.php", ignoreCase = true)) url = url.dropLast(10)
        if (url.isEmpty()) return null
        // Stored in OkHttp's canonical form, so a typed space and a typed %20
        // become one value rather than two spellings of the same server.
        return runCatching { url.toHttpUrl().toString().trimEnd('/') }.getOrNull()
    }

    fun isInsecure(url: String) = url.startsWith("http://", ignoreCase = true)

    /** Whether http:// or https:// was typed, rather than left to the app. */
    fun hasScheme(input: String): Boolean = input.trim().matches(SCHEME)

    /** The same address over plain http. */
    fun plainHttp(url: String): String = "http://" + url.substringAfter("://")

    /**
     * Whether [host] is on a private network -- this one, a VPN, a tailnet --
     * rather than the internet, judged from the address as typed.
     *
     * The only places where a server is tried over plain http without being
     * asked: there the server is reached over the LAN, or a tunnel that is
     * encrypted itself (Tailscale's 100.64.0.0/10 and fd7a:115c:a1e0::/48,
     * its MagicDNS names under ts.net). A public name that will not speak
     * https is never tried over http unasked, since the password would cross
     * the internet in the clear. Names are not looked up for this: whoever
     * answers DNS on a hostile network could make any name look private.
     */
    fun isPrivate(host: String): Boolean {
        val name = host.trim().lowercase().removePrefix("[").removeSuffix("]").removeSuffix(".")
        if (name.isEmpty()) return false
        ipv4(name)?.let { (a, b) ->
            return a == 10 || a == 127 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }
        if (':' in name) {
            if (name == "::1") return true
            val first = name.substringBefore(':').padStart(4, '0')
            return first.startsWith("fc") || first.startsWith("fd") ||
                first.startsWith("fe8") || first.startsWith("fe9") ||
                first.startsWith("fea") || first.startsWith("feb")
        }
        return name == "localhost" || '.' !in name ||
            PRIVATE_SUFFIXES.any { name.endsWith(it) }
    }

    private val PRIVATE_SUFFIXES = listOf(
        ".local", ".lan", ".home", ".home.arpa", ".internal", ".localdomain", ".localhost", ".ts.net",
    )

    /** The first two octets of a dotted IPv4 address, or null when [name] is not one. */
    private fun ipv4(name: String): Pair<Int, Int>? {
        val parts = name.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { part ->
            if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
            part.toInt().takeIf { it in 0..255 } ?: return null
        }
        return octets[0] to octets[1]
    }
}

/**
 * Whether a remembered position is worth returning to, and how many to keep.
 *
 * Pure on purpose. SharedPreferences needs a device, but the rules that
 * actually have edge cases -- the two ends of a video, and eviction -- do not,
 * so they are separated out and tested on the host.
 */
object ResumePolicy {

    /** Below this, starting over is what the viewer wanted anyway. */
    const val MIN_POSITION_MS = 10_000L

    /** Within this of the end, the video is finished, not paused. */
    const val END_MARGIN_MS = 15_000L

    /** Enough for a long watchlist; bounded so preferences stay small. */
    const val MAX_REMEMBERED = 200

    /**
     * Resuming a film two seconds from the end is worse than starting it, and
     * so is resuming ten seconds in. Both ends are excluded.
     *
     * A duration of zero means the player does not know it yet -- live, or not
     * prepared -- in which case a stored position is still worth honouring.
     */
    fun shouldResume(positionMs: Long, durationMs: Long): Boolean {
        if (positionMs < MIN_POSITION_MS) return false
        if (durationMs <= 0) return true
        return positionMs < durationMs - END_MARGIN_MS
    }

    /**
     * [entries] with [path] at [positionMs] -- or gone, at zero -- as the most
     * recent, and pruned to [MAX_REMEMBERED].
     *
     * Taken out and put back rather than overwritten: a map keeps a key where
     * it was first inserted, so a film watched again tonight stayed as old as
     * the first time it was watched, and was the first to be forgotten.
     */
    fun remembered(entries: Map<String, Long>, path: String, positionMs: Long): Map<String, Long> {
        val updated = LinkedHashMap(entries)
        updated.remove(path)
        if (positionMs > 0) updated[path] = positionMs
        return ResumePolicy.prune(updated, ResumePolicy.MAX_REMEMBERED)
    }

    /**
     * Keep the most recent entries.
     *
     * Positions are milliseconds into a file, not timestamps, so they cannot
     * order themselves; insertion order is the only recency available, and
     * LinkedHashMap preserves it.
     */
    fun prune(entries: Map<String, Long>, limit: Int): Map<String, Long> {
        if (limit <= 0) return emptyMap()
        if (entries.size <= limit) return entries
        return entries.entries.drop(entries.size - limit).associate { it.key to it.value }
    }
}
