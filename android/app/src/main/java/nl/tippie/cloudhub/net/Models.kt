package nl.tippie.cloudhub.net

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** One row of a folder listing, matching FileService::entry() exactly. */
@Serializable
data class FileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val modified: String = "",
    val extension: String? = null,
    /** The server already has a cached frame for this video. */
    val hasThumbnail: Boolean = false,
) {
    val ext: String get() = (extension ?: name.substringAfterLast('.', "")).removePrefix(".").lowercase()

    val kind: Kind get() = when {
        isDirectory -> Kind.FOLDER
        ext in IMAGE -> Kind.IMAGE
        ext in VIDEO -> Kind.VIDEO
        ext in AUDIO -> Kind.AUDIO
        ext == "pdf" -> Kind.PDF
        ext in TEXT -> Kind.TEXT
        else -> Kind.OTHER
    }

    enum class Kind { FOLDER, IMAGE, VIDEO, AUDIO, PDF, TEXT, OTHER }

    companion object {
        // Kept in step with the sets in public/assets/js/app.js.
        val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "avif")
        val VIDEO = setOf("mp4", "webm", "ogv", "ogg", "mov", "m4v", "avi", "mkv",
            "mpeg", "mpg", "3gp", "3g2", "ts", "m2ts", "mts")
        val AUDIO = setOf("mp3", "wav", "oga", "m4a", "aac", "flac", "opus")
        val TEXT = setOf("txt", "md", "csv", "log", "json", "xml", "yml", "yaml")
    }
}

@Serializable
data class User(val id: Int = 0, val username: String = "", val role: String = "viewer") {
    val canWrite get() = role == "editor" || role == "admin"
    val isAdmin get() = role == "admin"
}

@Serializable
data class AuthStatus(
    val authenticated: Boolean = false,
    val user: User? = null,
    val csrfToken: String = "",
    /**
     * Set while this session's password was right and its code is still
     * awaited -- after the app was closed on the code step, say -- so it can
     * carry on there rather than ask for the password again.
     */
    val twoFactor: SecondStep? = null,
)

@Serializable
data class LoginResult(
    val success: Boolean = false,
    val user: User? = null,
    val csrfToken: String = "",
    /**
     * Set, with success false, when the password was right but the account
     * uses two-step verification: the session is not signed in until the
     * code is checked (CloudHubApi.verifySignIn).
     */
    val twoFactor: SecondStep? = null,
    /** After signing in with a recovery code: how many are left. */
    val recoveryCodesLeft: Int? = null,
)

/*
 * Two-step verification, as three kinds of CloudHub server describe it.
 *
 *   - Codes by email only (Cloudhub-web): emailHint, a masked address such
 *     as "k•••@example.com", and emailAvailable. Changes say "email".
 *   - Codes by text message (Cloudhub-2): phoneEnding, a number's last two
 *     digits, and smsAvailable. Changes say "phone".
 *   - Either, chosen per account: channel ("email" or "sms") and a shown
 *     destination, keeping the text-message fields for older apps --
 *     smsAvailable there means "a code can be sent", whichever way.
 *
 * Each model below reads all three into one picture -- [CodeChannel], where
 * the code goes as it may be shown, and whether one can be sent -- so the
 * screens never ask which server they are talking to. The fields of each
 * kind are nullable, because "this server does not say" and "false" mean
 * different things.
 */

/** How codes reach an account. */
enum class CodeChannel { EMAIL, SMS }

private fun channelOf(channel: String?, emailHint: String?, phoneEnding: String?, method: String? = null): CodeChannel? = when {
    channel == "email" -> CodeChannel.EMAIL
    channel == "sms" -> CodeChannel.SMS
    emailHint != null -> CodeChannel.EMAIL
    phoneEnding != null -> CodeChannel.SMS
    method == "email" -> CodeChannel.EMAIL
    method == "sms" -> CodeChannel.SMS
    else -> null
}

/** As it may be shown: "k•••@example.com", or "••78" for a number. */
private fun shownDestination(destination: String?, emailHint: String?, phoneEnding: String?): String? =
    destination ?: emailHint ?: phoneEnding?.let { "••$it" }

/**
 * What the second step of signing in needs, as TwoFactor::signInInfo() on the
 * server describes it. Nothing has been sent yet unless [codeSent] says so:
 * the code is sent when the app asks for it.
 */
@Serializable
data class SecondStep(
    val method: String = "sms",
    /** "email" or "sms", from servers that do both. */
    val channel: String? = null,
    /** Where the code goes, as shown, from servers that do both. */
    val destination: String? = null,
    /** The last two digits of the number the code goes to, e.g. "78". */
    val phoneEnding: String? = null,
    /** The address the code goes to, masked: "k•••@example.com". Null with no address yet. */
    val emailHint: String? = null,
    val codeLength: Int = 6,
    /** Text-message servers: whether a code can be sent at all. */
    val smsAvailable: Boolean? = null,
    /** Email servers: whether a code can be emailed to this account. */
    val emailAvailable: Boolean? = null,
    val codeSent: Boolean = false,
    /** Seconds before another code may be asked for. */
    val resendIn: Int = 0,
    /** Seconds the code that was sent keeps working, when one was. */
    val expiresIn: Int? = null,
) {
    val codeChannel: CodeChannel get() = channelOf(channel, emailHint, phoneEnding, method) ?: CodeChannel.SMS

    val shownTo: String? get() = shownDestination(destination, emailHint, phoneEnding)

    /** False when no code can be sent to this account: a recovery code is the only way in. */
    val canSend: Boolean get() = smsAvailable ?: emailAvailable ?: true
}

/** A code was sent: where to, for how long it works, and when another may be asked for. */
@Serializable
data class CodeSent(
    val sent: Boolean = false,
    val channel: String? = null,
    val destination: String? = null,
    val phoneEnding: String? = null,
    val emailHint: String? = null,
    val expiresIn: Int? = null,
    val resendIn: Int = 0,
    val codeLength: Int = 6,
) {
    val shownTo: String? get() = shownDestination(destination, emailHint, phoneEnding)
}

/** GET /api/users/me/two-factor: this account's two-step verification, and what the server can do. */
@Serializable
data class TwoFactorOverview(
    /** The server can send codes one way or another and its database is ready, so it can be turned on. */
    val available: Boolean = false,
    val schemaReady: Boolean = true,
    /** The server can text codes. Null from a server that only emails them. */
    val smsAvailable: Boolean? = null,
    /** The server can email codes. Null from a server that only texts them. */
    val emailAvailable: Boolean? = null,
    val enabled: Boolean = false,
    /** From servers that do both: whether a code can reach this account now. */
    val codeAvailable: Boolean? = null,
    val channel: String? = null,
    val destination: String? = null,
    val phoneEnding: String? = null,
    val emailHint: String? = null,
    val enabledAt: String? = null,
    val recoveryCodesLeft: Int = 0,
    val codeLength: Int = 6,
) {
    val canEmail: Boolean get() = emailAvailable == true
    val canText: Boolean get() = smsAvailable == true

    /** Whether this server sends codes by email at all, or by text at all, set up or not. */
    val speaksEmail: Boolean get() = emailAvailable != null
    val speaksSms: Boolean get() = smsAvailable != null

    /**
     * How codes reach this account while it is on. Null when it is off -- or
     * on with nowhere to send them: turned on for text messages on a server
     * that now only emails, which a recovery code then answers.
     */
    val codeChannel: CodeChannel? get() = if (!enabled) null else channelOf(channel, emailHint, phoneEnding)

    val shownTo: String? get() = if (enabled) shownDestination(destination, emailHint, phoneEnding) else null

    /** Whether a code can be sent to this account now. */
    val codeReachable: Boolean get() = codeAvailable ?: when (codeChannel) {
        CodeChannel.EMAIL -> canEmail
        CodeChannel.SMS -> canText
        null -> false
    }
}

/**
 * One step of a change to two-step verification: the code the server is
 * waiting for, and -- once [done] -- what changed.
 *
 * Turning it on, moving it to a new address or number, turning it off and new
 * recovery codes are each start -> confirm. A move can take two codes, the
 * current address's or phone's first ([stage] "current") and then the new
 * one's ("new"); a confirm that is not [done] is the next of them.
 */
@Serializable
data class TwoFactorStage(
    val done: Boolean = false,
    /** email, phone, disable or recovery. */
    val action: String = "",
    /** current: where codes go now; new: the address or number being moved to. */
    val stage: String = "",
    val channel: String? = null,
    val destination: String? = null,
    val phoneEnding: String? = null,
    val emailHint: String? = null,
    val codeLength: Int = 6,
    /** The current address or phone may be answered with a recovery code instead. Never a new one. */
    val recoveryAllowed: Boolean = false,
    val sent: Boolean = false,
    val resendIn: Int = 0,
    val expiresIn: Int? = null,
    /** The change is under way but its code could not be sent; ask again, or use a recovery code. */
    val error: StageProblem? = null,
    /** Once done: whether it is now on. */
    val enabled: Boolean? = null,
    /** Once done, when it was turned on or new ones were asked for. Shown once, never again. */
    val recoveryCodes: List<String>? = null,
    val recoveryCodesLeft: Int? = null,
) {
    val shownTo: String? get() = shownDestination(destination, emailHint, phoneEnding)

    /** How this stage's code goes, where the answer says. */
    val stageChannel: CodeChannel? get() = channelOf(channel, emailHint, phoneEnding)
}

@Serializable
data class StageProblem(val code: String = "", val message: String = "", val retryAfter: Int = 0)

@Serializable
data class SearchResult(
    val query: String = "",
    val results: List<FileEntry> = emptyList(),
    /** A cap was reached, so this is not the whole answer. */
    val truncated: Boolean = false,
    /**
     * The server stopped for time, not at a cap: the same request again carries
     * on where it stopped. Absent from servers that answer in one go.
     */
    val incomplete: Boolean = false,
    val scanned: Int = 0,
)

@Serializable
data class UploadStatus(
    val id: String = "",
    val name: String = "",
    val size: Long = 0,
    /** What the server actually holds. A resume continues from here. */
    val received: Long = 0,
    val complete: Boolean = false,
    val chunkBytes: Long = 8L * 1024 * 1024,
)

@Serializable
data class UploadComplete(val success: Boolean = false, val name: String = "", val path: String = "")

@Serializable
data class TrashEntry(
    val id: String = "",
    val name: String = "",
    val originalPath: String = "",
    val isDirectory: Boolean = false,
    val bytes: Long = 0,
    val files: Int = 0,
    val deletedAt: String = "",
    val deletedBy: String? = null,
)

@Serializable
data class TrashListing(
    val enabled: Boolean = true,
    val retentionDays: Int = 0,
    val entries: List<TrashEntry> = emptyList(),
)

/**
 * One subtitle file found beside a video, matching SubtitleService::tracksFor().
 *
 * `url` is where the track is fetched from, and it is always WebVTT however
 * the file on the server is written -- the server converts SubRip on the way
 * out, so nothing here has to know about .srt.
 */
@Serializable
data class SubtitleTrack(
    val id: String = "",
    val path: String = "",
    val name: String = "",
    val label: String = "",
    val language: String = "",
    val forced: Boolean = false,
    val url: String = "",
)

@Serializable
data class SubtitleListing(
    val path: String = "",
    val tracks: List<SubtitleTrack> = emptyList(),
)

@Serializable
data class ShareLink(
    val token: String = "",
    val url: String = "",
    val name: String = "",
    val kind: String = "",
    val expiresAt: String? = null,
)

/**
 * The account's favorites, from /api/favorites, most recently starred first.
 *
 * Each is an ordinary listing row -- the server builds them with the same
 * FileService::entry() a folder listing uses -- so every card, viewer and
 * player takes one without knowing where it came from.
 */
@Serializable
data class FavoritesListing(
    val favorites: List<FileEntry> = emptyList(),
    /** How many one account may keep. */
    val limit: Int = 0,
)

/** The answer to starring or unstarring, with the path as the server stored it. */
@Serializable
data class FavoriteResult(
    val success: Boolean = false,
    val favorite: Boolean = false,
    val path: String = "",
    val message: String = "",
)

@Serializable
data class SimpleResult(
    val success: Boolean = false,
    val message: String = "",
    val trashed: Boolean = false,
    /** A delete into the trash: the entry that restores it, which is what Undo needs. */
    val id: String? = null,
    /**
     * A rename or a restore: where the file is now. Not always where it was
     * asked to go -- a name already taken gets " (2)" -- so this, not the
     * request, is the path to use afterwards.
     */
    val path: String? = null,
    val name: String? = null,
)

/** A bulk move or copy: partial success is reported per item, never hidden. */
@Serializable
data class RelocateResult(
    val success: Boolean = false,
    val completed: Int = 0,
    val failed: List<Failure> = emptyList(),
) {
    @Serializable data class Failure(val path: String = "", val message: String = "")
}

@Serializable
data class ServerConfigInfo(
    val readOnly: Boolean = false,
    val allowDelete: Boolean = true,
    val allowOverwrite: Boolean = true,
    val maxUploadMb: Int = 2048,
    val maxUploadFiles: Int = 20,
    val chunkMb: Int = 8,
    /*
     * The duplicate finder's limits, and whether it is there at all.
     *
     * The server publishes these so a client reads them rather than keeping a
     * second copy of the defaults -- and their absence is how it says this
     * build has no duplicate finder, which is a better answer than a 404 from
     * a route the user was just offered.
     */
    val duplicateMinBytes: Long? = null,
    val duplicateScanSeconds: Int? = null,
    val duplicateMaxFiles: Int? = null,
    /**
     * The server's thumbnail format, which goes in every thumbnail URL: the
     * server sends thumbnails cacheable for a year, so when it starts making
     * them differently -- larger, as it did at 2 -- only a new URL makes a
     * cache let go of the old ones. Absent from a server that keeps no
     * thumbnails, and then the URL carries none.
     */
    val thumbnailFormat: Int? = null,
    /** Present when the server can make thumbnails ahead of time; see ThumbnailScanProgress. */
    val thumbnailScanSeconds: Int? = null,
    /**
     * The server keeps a client's picture of a photo it cannot make a
     * thumbnail of itself: one over its decode limit, or in a format it
     * cannot read. Absent before 5.4.1, whose servers keep video frames only.
     */
    val clientPhotoThumbnails: Boolean = false,
)

/**
 * How far the server's thumbnail scan has got, from /api/thumbnails/scan.
 *
 * The scan gives every photo already in the store a thumbnail before anyone
 * opens its folder: `walk` lists what is there, `make` makes what is
 * missing, `sweep` clears what belongs to nothing. POST carries it on, a
 * slice at a time, while [done] is false; GET reads it.
 */
@Serializable
data class ThumbnailScanProgress(
    /** False until a scan has ever run on this server. */
    val started: Boolean = false,
    val done: Boolean = false,
    /** Someone else's slice holds the scan -- another device, or the server's own tool. */
    val busy: Boolean = false,
    val phase: String? = null,
    /** Photos and videos found so far, and how many of them have been checked. */
    val found: Int = 0,
    val processed: Int = 0,
    val generated: Int = 0,
    /** Already had a current thumbnail. */
    val valid: Int = 0,
    /** Video frames brought across from the server's old layout. */
    val adopted: Int = 0,
    /** Not readable as images; not tried again until they change. */
    val failed: Int = 0,
    val skipped: Int = 0,
    val removed: Int = 0,
    val startedAt: String? = null,
    val finishedAt: String? = null,
)

/** What one account is using, from /api/storage/me -- readable by anyone. */
@Serializable
data class MyStorage(
    val usedBytes: Long = 0,
    val quotaBytes: Long = 0,
    val storeUsedBytes: Long = 0,
    val storageLimitBytes: Long = 0,
    val diskFreeBytes: Long = 0,
    val diskTotalBytes: Long = 0,
    val files: Int = 0,
    val folders: Int = 0,
    val trash: StorageBucket = StorageBucket(),
    val versions: StorageBucket = StorageBucket(),
    val cached: Boolean = false,
    val measuredAt: String? = null,
    val isAdmin: Boolean = false,
)

/**
 * One slice of a duplicate scan -- or, once `done`, its result.
 *
 * Hashing a media library does not finish inside one request on a phone, so
 * the server's contract is a poll loop: POST to start, POST again while `done`
 * is false, GET to read the last result without doing any work. Every reply
 * carries the whole picture so far, which is why the screen can list groups
 * while the scan is still running.
 *
 * Matches are byte-for-byte identical only. A photo saved again at another
 * size is a different file and is not reported -- calling that a duplicate is
 * how somebody loses their only copy of something.
 */
@Serializable
data class DuplicateScan(
    val path: String = "/",
    /**
     * "all" when the scan covered every kind of file, as this server's does.
     * Beyond the contract, so absent from a server that does not say -- which
     * is not the same as saying it looked at photos and videos only.
     */
    val scope: String? = null,
    val done: Boolean = false,
    /**
     * Present, and false, only in the reply to a GET before anything has been
     * scanned. A slice of a real scan omits it, which is why it defaults true.
     */
    val started: Boolean = true,
    /** Files walked, and how many shared a size with another. */
    val scanned: Int = 0,
    val candidates: Int = 0,
    /** Progress through the candidates, and how many were read rather than
     *  answered from the server's digest cache. */
    val hashed: Int = 0,
    val computed: Int = 0,
    val toHash: Int = 0,
    /** True when the walk hit the server's file limit: the result is partial. */
    val truncated: Boolean = false,
    val groups: List<DuplicateGroup> = emptyList(),
    /** Copies that could go: the sum over groups of (count - 1). */
    val duplicateFiles: Int = 0,
    val reclaimable: Long = 0,
    val startedAt: String? = null,
    val finishedAt: String? = null,
)

/** One set of files that are byte-for-byte the same. */
@Serializable
data class DuplicateGroup(
    val bytes: Long = 0,
    val count: Int = 0,
    /** What deleting all but one copy would give back: bytes x (count - 1). */
    val reclaimable: Long = 0,
    val files: List<DuplicateFile> = emptyList(),
    /**
     * What the set is -- "image", "video", "document", "audio", "archive" or
     * "other" -- as the server's own categories say, so a HEIC counts as a
     * photo. Beyond the contract; null from a server that does not say, when
     * the names are read instead (DuplicateRules.kindOf).
     */
    val kind: String? = null,
)

/**
 * One copy.
 *
 * The path is all the server sends -- no name, no folder -- so both are taken
 * from it here rather than asked for.
 */
@Serializable
data class DuplicateFile(
    val path: String = "",
    val bytes: Long = 0,
    /** Seconds since the epoch, as the server stats it. */
    val mtime: Long = 0,
)

@Serializable
data class StorageBucket(val bytes: Long = 0, val files: Int = 0, val entries: Int = 0)

/** The whole-server report from /api/storage/usage. Admins only. */
@Serializable
data class ServerStorage(
    val bytes: Long = 0,
    val files: Int = 0,
    // /api/storage/usage sends `folders` as a list of per-folder rows, not a
    // count -- so a `folders: Int` here made kotlinx throw on the whole
    // payload (a JSON array is not an Int, and ignoreUnknownKeys does not cover
    // a type mismatch on a declared key), and every admin's serverStorage()
    // call failed silently, leaving the "By account" section blank. This
    // client does not display the per-folder breakdown, so the key is left as
    // a tolerated unknown rather than modelled.
    val diskFree: Long = 0,
    val diskTotal: Long = 0,
    val trash: StorageBucket = StorageBucket(),
    val versions: StorageBucket = StorageBucket(),
    val storageLimitBytes: Long = 0,
    val userQuotaBytes: Long = 0,
    val cached: Boolean = false,
    val measuredAt: String? = null,
    val byUser: List<AccountUsage> = emptyList(),
    val largest: List<LargestFile> = emptyList(),
)

@Serializable
data class AccountUsage(
    val userId: Int? = null,
    val username: String? = null,
    val bytes: Long = 0,
    val files: Int = 0,
)

@Serializable
data class LargestFile(val path: String = "", val bytes: Long = 0)
