package nl.tippie.cloudhub.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.InputStream

/**
 * One function per endpoint the app uses.
 *
 * Every call is addressed in the portable front-controller form the web client
 * uses -- {base}/?route=%2Fapi%2Ffiles%2Flist&path=... -- which
 * Http::requestPath() prefers over a rewritten path. That way the app works
 * whether or not the deployment has URL rewriting configured, which is exactly
 * the sort of difference a self-hosted install varies on.
 */
class CloudHubApi(
    @Volatile var baseUrl: String,
    private val client: CloudHubClient,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * Public so Coil and the media player can build authenticated URLs.
     *
     * The trailing slash is not cosmetic. Requests go to the front controller,
     * which is a directory -- the web client addresses it the same way, as
     * $frontController in public/index.php. Asking for the directory without
     * the slash makes a web server answer with a 301 to add one, and OkHttp
     * follows that by re-sending the request as a GET with the body dropped
     * (HttpMethod.redirectsToGet, the same rule browsers use). The query
     * survives, so route=/api/auth/login arrives -- as a GET, which matches no
     * route, and the reply is "API endpoint not found" naming an endpoint that
     * plainly exists. Every write broke this way on a subdirectory install:
     * login, upload (PUT) and delete (DELETE) alike.
     *
     * Concatenated rather than addPathSegment(""), which would turn a bare
     * origin -- whose path is already "/" -- into "//".
     */
    fun url(route: String, vararg query: Pair<String, String?>): HttpUrl {
        val front = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        val builder = front.toHttpUrl().newBuilder()
            .addQueryParameter("route", route)
        for ((key, value) in query) if (value != null) builder.addQueryParameter(key, value)
        return builder.build()
    }

    /**
     * The server's thumbnail format, once known: read from the config and
     * kept across launches (see [onThumbnailFormat]), so the first screen of a
     * new launch asks with the same URLs as the last one did.
     */
    @Volatile var thumbnailFormat: Int? = null

    /** Told when the config says what the format is, so it can be kept. */
    @Volatile var onThumbnailFormat: ((Int?) -> Unit)? = null

    /**
     * Whether the server keeps a picture of a photo drawn here, where it
     * cannot make that photo's thumbnail itself: from the config, so false
     * until it has been read, and for a server from before 5.4.1.
     */
    @Volatile var takesPhotoThumbnails: Boolean = false

    /**
     * A thumbnail, never the original: a 512 px WebP the server makes once and
     * keeps. The file's modified time and size and the server's thumbnail
     * format are in the URL, so a replaced file or a new format is a new URL --
     * the caches here and on the server hold one for a year, keyed on exactly
     * this. The size is there because times are whole seconds: a photo
     * replaced within the second it arrived keeps its time, rarely its size.
     */
    fun thumbnailUrl(entry: FileEntry): HttpUrl = thumbnailUrlFor(entry.path, thumbnailVersion(entry.modified, entry.size))

    /**
     * The same for a path with no listing row behind it -- the duplicates
     * screen has paths, times and sizes, not entries.
     */
    fun thumbnailUrlFor(path: String, version: String? = null): HttpUrl =
        url("/api/thumbnail", "path" to path, "v" to version, "t" to thumbnailFormat?.toString())

    fun streamUrl(path: String): HttpUrl = url("/api/files/stream", "path" to path)

    fun downloadUrl(path: String): HttpUrl = url("/api/files/download", "path" to path)

    /**
     * [version] -- the listing's modified time -- changes the URL when the file
     * does, as it does for a thumbnail, so a cache keyed on the URL can never
     * hand back the old bytes of a file replaced under the same name. The
     * server ignores it.
     */
    fun previewUrl(path: String, version: String? = null): HttpUrl =
        url("/api/files/preview", "path" to path, "v" to version)

    fun subtitleUrl(path: String): HttpUrl = url("/api/files/subtitle", "path" to path)

    /**
     * The subtitle files sitting beside a video.
     *
     * Empty for most files, so the caller starts playback first and adds what
     * comes back -- a film must never wait on its subtitles, let alone fail
     * for want of them.
     */
    suspend fun subtitles(path: String): List<SubtitleTrack> =
        get("/api/files/subtitles", "path" to path) { decode<SubtitleListing>(it).tracks }

    /* ---- auth ----------------------------------------------------------- */

    suspend fun status(): AuthStatus = get("/api/auth/status") {
        decode<AuthStatus>(it).also { s -> client.csrfToken = s.csrfToken }
    }

    /**
     * Sign in with a password.
     *
     * For an account with two-step verification a right password is only
     * half of it: the server answers 401 TWO_FACTOR_REQUIRED, with a fresh
     * session and CSRF token that are not signed in yet. That comes back as a
     * [LoginResult] carrying [LoginResult.twoFactor] rather than as an error,
     * because it is the next step and not a failure -- a wrong password is
     * still thrown as an [ApiError].
     */
    suspend fun login(username: String, password: String): LoginResult = withContext(Dispatchers.IO) {
        val body = json.encodeToString(MapSerializer(String.serializer(), String.serializer()),
            mapOf("username" to username, "password" to password))
        val request = Request.Builder()
            .url(url("/api/auth/login"))
            .post(body.toRequestBody(jsonType))
            .header("X-CSRF-Token", client.csrfToken)
            .build()
        execute(
            request,
            onRefused = { status, text ->
                runCatching { json.decodeFromString<LoginResult>(text) }.getOrNull()
                    ?.takeIf { status == 401 && it.twoFactor != null && it.csrfToken.isNotEmpty() }
                    ?.also { r -> client.csrfToken = r.csrfToken }
            },
        ) { decode<LoginResult>(it).also { r -> client.csrfToken = r.csrfToken } }
    }

    suspend fun logout(): SimpleResult = post("/api/auth/logout", emptyMap()) { decode(it) }

    /* ---- the second step of signing in ------------------------------------
     *
     * For a session whose password was right and whose account wants a code
     * as well, by email or by text message (see SecondStep). Each acts on that session's waiting sign-in; once it has
     * lapsed (15 minutes) or been cancelled they answer 401
     * TWO_FACTOR_EXPIRED, which means "enter the password again".
     */

    /** Send a code to the account's address or phone. Refused for a while after the last one. */
    suspend fun sendSignInCode(): CodeSent = post("/api/auth/two-factor/send", emptyMap()) { decode(it) }

    /** Check the code; on success the session is signed in, with a new ID and CSRF token. */
    suspend fun verifySignIn(code: String): LoginResult =
        post("/api/auth/two-factor/verify", mapOf("code" to code)) {
            decode<LoginResult>(it).also { r -> client.csrfToken = r.csrfToken }
        }

    /** Sign in with one of the account's recovery codes instead. Each works once. */
    suspend fun verifySignInWithRecoveryCode(recoveryCode: String): LoginResult =
        post("/api/auth/two-factor/verify", mapOf("recoveryCode" to recoveryCode)) {
            decode<LoginResult>(it).also { r -> client.csrfToken = r.csrfToken }
        }

    /** Give the waiting sign-in up; a code already sent stops working. */
    suspend fun cancelSignIn(): SimpleResult = post("/api/auth/two-factor/cancel", emptyMap()) { decode(it) }

    /* ---- managing two-step verification -----------------------------------
     *
     * The signed-in account's own. Like the password, open to every role, and
     * every change asks for the current password and a code; see
     * TwoFactorStage for the shape of a change.
     */

    suspend fun twoFactor(): TwoFactorOverview = get("/api/users/me/two-factor") { decode(it) }

    /**
     * Begin a change: "email" or "phone" turns it on or moves codes to
     * [destination] -- the new address, or the new number -- "disable" turns
     * it off, "recovery" replaces the recovery codes. With [useRecoveryCode]
     * the current address or phone is answered with a recovery code, so
     * nothing is sent to it -- for a mailbox or a phone that is out of reach.
     */
    suspend fun startTwoFactorChange(
        action: String,
        currentPassword: String,
        destination: String? = null,
        useRecoveryCode: Boolean = false,
    ): TwoFactorStage =
        post("/api/users/me/two-factor/start", twoFactorStartBody(action, currentPassword, destination, useRecoveryCode)) { decode(it) }

    /** Send the code for the change under way again. */
    suspend fun resendTwoFactorCode(): TwoFactorStage =
        post("/api/users/me/two-factor/resend", emptyMap()) { decode(it) }

    /** Answer the step the change is at with the code that was sent. */
    suspend fun confirmTwoFactorChange(code: String): TwoFactorStage =
        post("/api/users/me/two-factor/confirm", mapOf("code" to code)) { decode(it) }

    /** Answer the current address's or phone's step with a recovery code instead. */
    suspend fun confirmTwoFactorChangeWithRecoveryCode(recoveryCode: String): TwoFactorStage =
        post("/api/users/me/two-factor/confirm", mapOf("recoveryCode" to recoveryCode)) { decode(it) }

    /** Abandon the change under way; its code stops working. */
    suspend fun cancelTwoFactorChange(): SimpleResult =
        post("/api/users/me/two-factor/cancel", emptyMap()) { decode(it) }

    suspend fun config(): ServerConfigInfo =
        get<ServerConfigInfo>("/api/files/config") { decode(it) }.also { config ->
            takesPhotoThumbnails = config.clientPhotoThumbnails
            if (config.thumbnailFormat != thumbnailFormat) {
                thumbnailFormat = config.thumbnailFormat
                onThumbnailFormat?.invoke(config.thumbnailFormat)
            }
        }

    /**
     * Carry the server's thumbnail scan on for one slice -- about
     * [ServerConfigInfo.thumbnailScanSeconds] -- and say how far it has got.
     * [restart] begins a new one; otherwise a finished scan less than a day
     * old answers at once, doing nothing. Needs write access.
     */
    suspend fun continueThumbnailScan(restart: Boolean = false): ThumbnailScanProgress =
        postJson("/api/thumbnails/scan", """{"restart":$restart}""") { decode(it) }

    /** How far the thumbnail scan has got, doing no work. Anyone signed in may ask. */
    suspend fun thumbnailScan(): ThumbnailScanProgress = get("/api/thumbnails/scan") { decode(it) }

    /* ---- storage --------------------------------------------------------- */

    /** This account's own usage. Any signed-in account may read it. */
    suspend fun myStorage(): MyStorage = get("/api/storage/me") { decode(it) }

    /**
     * The whole-server report. Admins only, and the only place a fresh
     * measurement can be asked for -- it walks the entire store.
     */
    suspend fun serverStorage(refresh: Boolean = false): ServerStorage =
        if (refresh) get("/api/storage/usage", "refresh" to "1") { decode(it) }
        else get("/api/storage/usage") { decode(it) }

    /* ---- duplicates -------------------------------------------------------
     *
     * A poll loop, because hashing a media library does not finish inside one
     * request: start a scan, ask it to carry on until it says it is done, and
     * read the last result whenever the screen is opened again.
     *
     * Reading needs only a signed-in account; starting one needs write access,
     * because a scan walks the whole store and reads files.
     */

    /** Start again from the beginning, and do the first slice of the work. */
    suspend fun startDuplicateScan(path: String = "/"): DuplicateScan =
        postJson("/api/duplicates/scan", """{"path":${str(path)},"restart":true}""") { decode(it) }

    /** Carry on. Repeat while the reply says `done` is false. */
    suspend fun continueDuplicateScan(path: String = "/"): DuplicateScan =
        postJson("/api/duplicates/scan", """{"path":${str(path)}}""") { decode(it) }

    /** What the last scan found, without doing any work. */
    suspend fun lastDuplicateScan(): DuplicateScan = get("/api/duplicates/scan") { decode(it) }

    /** Throw the saved scan away. */
    suspend fun forgetDuplicateScan(): SimpleResult =
        request("/api/duplicates/scan", "DELETE", "{}") { decode(it) }

    /**
     * Change the signed-in account's own password.
     *
     * Exempt from the write capability on the server, deliberately: a viewer
     * must be able to rotate their own credentials.
     */
    suspend fun changePassword(current: String, replacement: String): SimpleResult =
        post("/api/users/me/password",
            mapOf("currentPassword" to current, "newPassword" to replacement)) { decode(it) }

    /* ---- browsing -------------------------------------------------------- */

    suspend fun list(path: String): List<FileEntry> =
        get("/api/files/list", "path" to path) { decode(it) }

    /**
     * [budgetMs] asks the server to answer with what it has found after that
     * long; see [SearchResult.incomplete]. A server without the parameter
     * ignores it.
     */
    suspend fun search(query: String, under: String = "/", budgetMs: Int? = null): SearchResult =
        get("/api/files/search", "q" to query, "path" to under, "budget" to budgetMs?.toString()) { decode(it) }

    /* ---- changing things -------------------------------------------------- */

    suspend fun makeFolder(path: String): SimpleResult =
        post("/api/files/mkdir", mapOf("path" to path)) { decode(it) }

    suspend fun rename(from: String, to: String): SimpleResult =
        post("/api/files/rename", mapOf("oldPath" to from, "newPath" to to)) { decode(it) }

    suspend fun move(paths: List<String>, destination: String): RelocateResult =
        postJson("/api/files/move", buildRelocateBody(paths, destination)) { decode(it) }

    suspend fun copy(paths: List<String>, destination: String): RelocateResult =
        postJson("/api/files/copy", buildRelocateBody(paths, destination)) { decode(it) }

    /** Goes to the trash unless the server has it disabled; the reply says which. */
    suspend fun delete(path: String): SimpleResult =
        request("/api/files/delete", "DELETE", """{"path":${str(path)}}""") { decode(it) }

    /* ---- trash ------------------------------------------------------------ */

    suspend fun trash(): TrashListing = get("/api/trash") { decode(it) }

    suspend fun restore(id: String): SimpleResult =
        post("/api/trash/restore", mapOf("id" to id)) { decode(it) }

    suspend fun purge(id: String): SimpleResult =
        post("/api/trash/purge", mapOf("id" to id)) { decode(it) }

    suspend fun emptyTrash(): SimpleResult =
        postJson("/api/trash/purge", """{"all":true}""") { decode(it) }

    /* ---- favorites ---------------------------------------------------------
     *
     * The account's own stars. Not gated on the write capability -- a viewer
     * keeps favorites too -- but both writes still carry the CSRF token, which
     * request() adds. Starring twice and unstarring what is not starred are
     * both answered with success, so a double tap is never an error.
     */

    suspend fun favorites(): FavoritesListing = get("/api/favorites") { decode(it) }

    suspend fun addFavorite(path: String): FavoriteResult =
        postJson("/api/favorites", """{"path":${str(path)}}""") { decode(it) }

    suspend fun removeFavorite(path: String): FavoriteResult =
        request("/api/favorites", "DELETE", """{"path":${str(path)}}""") { decode(it) }

    /* ---- share links ------------------------------------------------------ */

    suspend fun createShare(path: String, expiresInHours: Int?): ShareLink =
        postJson("/api/shares/create", buildString {
            append("""{"filePath":${json.encodeToString(String.serializer(), path)}""")
            if (expiresInHours != null) append(""","expiresInHours":$expiresInHours""")
            append("}")
        }) { decode(it) }

    /**
     * Revoke by token, not by path.
     *
     * A link outlives the file it points at -- the file can be renamed or
     * moved -- so the token is what identifies it. The route is a DELETE.
     */
    suspend fun revokeShare(token: String): SimpleResult =
        request("/api/shares/revoke", "DELETE", """{"token":${str(token)}}""") { decode(it) }

    /* ---- uploads ---------------------------------------------------------- */

    suspend fun uploadInit(id: String, targetPath: String, name: String, size: Long): UploadStatus =
        postJson("/api/uploads/init", """
            {"uploadId":${str(id)},"targetPath":${str(targetPath)},
             "name":${str(name)},"size":$size,"conflict":"rename"}
        """.trimIndent()) { decode(it) }

    suspend fun uploadStatus(id: String): UploadStatus =
        get("/api/uploads/status", "id" to id) { decode(it) }

    /**
     * Send one chunk from the given offset.
     *
     * The body is streamed from the file rather than read into memory: a phone
     * uploading a 4 GB video must not need 4 GB of heap.
     */
    suspend fun uploadChunk(id: String, offset: Long, body: RequestBody): UploadStatus =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url(url("/api/uploads/chunk", "id" to id))
                .put(body)
                .header("X-Upload-Offset", offset.toString())
                .header("X-CSRF-Token", client.csrfToken)
                .build()
            execute(request) { decode<UploadStatus>(it) }
        }

    suspend fun uploadComplete(id: String): UploadComplete =
        post("/api/uploads/complete", mapOf("id" to id)) { decode(it) }

    suspend fun uploadCancel(id: String): SimpleResult =
        request("/api/uploads/cancel", "DELETE", """{"id":${str(id)}}""") { decode(it) }

    /* ---- raw bytes --------------------------------------------------------- */

    /** Opens a download for streaming to disk; the caller closes the body. */
    suspend fun openDownload(path: String): ResponseBody = withContext(Dispatchers.IO) {
        val response = client.okHttp.newCall(Request.Builder().url(downloadUrl(path)).build()).execute()
        if (!response.isSuccessful) {
            val body = response.body?.string()
            response.close()
            throw ApiError.from(response, body)
        }
        response.body ?: throw ApiError(response.code, "EMPTY", "The server sent no content.")
    }

    /**
     * Hand a thumbnail made here back to the server, so the web app and other
     * devices benefit too: a video's frame, or a photo's picture where the
     * server could not make one (a server from before 5.4.1 takes frames only).
     * The route keeps its old name: older servers know it by that.
     */
    suspend fun contributeThumbnail(path: String, webpBase64: String): SimpleResult =
        postJson("/api/thumbnail/video",
            """{"path":${str(path)},"image":${str(webpBase64)}}""") { decode(it) }

    /* ---- plumbing ---------------------------------------------------------- */

    private fun str(value: String) = json.encodeToString(String.serializer(), value)

    private fun buildRelocateBody(paths: List<String>, destination: String) = buildString {
        append("""{"destination":${str(destination)},"paths":[""")
        append(paths.joinToString(",") { str(it) })
        append("]}")
    }

    private inline fun <reified T> decode(body: String): T =
        json.decodeFromString(body)

    private suspend fun <T> get(
        route: String,
        vararg query: Pair<String, String?>,
        parse: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        execute(Request.Builder().url(url(route, *query)).get().build(), parse)
    }

    private suspend fun <T> post(route: String, body: Map<String, String>, parse: (String) -> T): T =
        postJson(route, json.encodeToString(MapSerializer(String.serializer(), String.serializer()), body), parse)

    private suspend fun <T> postJson(route: String, body: String, parse: (String) -> T): T =
        request(route, "POST", body, parse)

    private suspend fun <T> request(
        route: String,
        method: String,
        body: String,
        parse: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url(route))
            .method(method, body.toRequestBody(jsonType))
            // Every mutating route verifies this; see the guard in
            // public/index.php that calls Auth::verifyCsrf().
            .header("X-CSRF-Token", client.csrfToken)
            .build()
        execute(request, parse)
    }

    private fun <T> execute(request: Request, parse: (String) -> T): T = execute(request, { _, _ -> null }, parse)

    /**
     * [onRefused] may turn a refusal into an answer -- sign-in's
     * TWO_FACTOR_REQUIRED is a 401 that is really the next step -- by
     * returning non-null; anything it declines is thrown as an [ApiError].
     */
    private fun <T> execute(request: Request, onRefused: (Int, String) -> T?, parse: (String) -> T): T {
        client.okHttp.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // A redirect that quietly turned a write into a GET surfaces as
                // a 404 for an endpoint that exists, which tells the user
                // nothing they can act on. Name the real problem instead.
                if (response.priorResponse != null &&
                    request.method != "GET" && response.request.method == "GET"
                ) {
                    throw ApiError(
                        status = response.code,
                        code = "REDIRECTED",
                        message = "The server redirected this request, which drops it. " +
                            "Check the server address is exactly right.",
                        requestId = response.header("X-Request-ID"),
                    )
                }
                onRefused(response.code, body)?.let { return it }
                throw ApiError.from(response, body)
            }
            return parse(body)
        }
    }
}

/**
 * A thumbnail URL's `v`: the file's time and size together, the way the web
 * client writes it too (see [CloudHubApi.thumbnailUrl]).
 */
fun thumbnailVersion(modified: String, size: Long): String = "$modified-$size"

/**
 * What POST /api/users/me/two-factor/start is sent: the new address under
 * "email", a new number under "phone" -- the names every kind of server reads.
 */
internal fun twoFactorStartBody(
    action: String,
    currentPassword: String,
    destination: String?,
    useRecoveryCode: Boolean,
): Map<String, String> = buildMap {
    put("action", action)
    put("currentPassword", currentPassword)
    if (destination != null) put(if (action == "email") "email" else "phone", destination)
    // Only ever "recovery". No server reads anything else from it, and each
    // defaults to its own way of sending, so naming one could only mislead.
    if (useRecoveryCode) put("method", "recovery")
}
