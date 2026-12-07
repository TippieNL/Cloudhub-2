package nl.tippie.cloudhub

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import coil.imageLoader
import nl.tippie.cloudhub.data.DownloadRules
import nl.tippie.cloudhub.data.MediaCache
import nl.tippie.cloudhub.net.FileEntry
import nl.tippie.cloudhub.ui.*
import nl.tippie.cloudhub.work.ForegroundMedia
import nl.tippie.cloudhub.work.StageResult
import nl.tippie.cloudhub.work.StagingSpace
import nl.tippie.cloudhub.work.ThumbnailScanWorker
import nl.tippie.cloudhub.work.UploadQueue
import nl.tippie.cloudhub.work.UploadWorker

/**
 * Where the app is; small enough that a navigation library would be ceremony.
 *
 * Each screen carries a key, which is what the state holder files its scroll
 * position and its text fields under. It is the identity of the screen rather
 * than of the visit, so leaving for a video and coming back finds the same
 * drawer of state.
 */
private sealed interface Screen {
    val key: String

    data object Setup : Screen { override val key = "setup" }
    /** Checking whether the stored session is still good; see the effect below. */
    data object Restoring : Screen { override val key = "restoring" }
    data object SignIn : Screen { override val key = "signin" }
    data object Files : Screen { override val key = "files" }
    data object Trash : Screen { override val key = "trash" }
    data object Storage : Screen { override val key = "storage" }
    data object Duplicates : Screen { override val key = "duplicates" }
    data object Favorites : Screen { override val key = "favorites" }
    data object SettingsScreen : Screen { override val key = "settingsscreen" }
    data object TwoFactor : Screen { override val key = "twofactor" }
    data class Images(val images: List<FileEntry>, val index: Int) : Screen {
        override val key get() = "images"
    }
    data class Play(val entry: FileEntry) : Screen {
        // Per video: two films should not share a drawer of state just
        // because both of them are "the player".
        override val key get() = "play:${entry.path}"
    }
}

class MainActivity : ComponentActivity() {

    private val app by lazy { CloudHubApp.from(this) }
    private lateinit var queue: UploadQueue

    /** Set when the file picker returns; consumed by the composition. */
    private val pendingUploads = mutableStateListOf<Uri>()
    private var uploadTarget = "/"

    /**
     * The gallery: Android's own photo picker, showing photos and videos
     * together. It needs no permission at all -- not READ_MEDIA_IMAGES, not
     * READ_MEDIA_VIDEO -- because the system runs the picker and hands back
     * only what was chosen. On older devices the contract falls back to
     * ACTION_OPEN_DOCUMENT by itself.
     */
    private val pickMedia = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PICKED)
    ) { uris ->
        if (uris.isNotEmpty()) enqueue(uris)
    }

    /** The document browser, kept alongside the gallery: it can offer a PDF. */
    private val pickFiles = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) enqueue(uris)
    }

    /**
     * Asked for when an upload is first queued, not at launch.
     *
     * A permission prompt with no context is noise; one that appears as you
     * start an upload explains itself. The answer changes nothing about the
     * upload -- only whether it can be watched from outside the app.
     */
    private val askNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun requestNotificationsOnce() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        if (app.settings.notificationsAsked) return
        app.settings.notificationsAsked = true
        askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    /**
     * Storage, on Android 9 and older only: see DownloadRules.
     *
     * Asked for by the Download tap itself, so the prompt explains itself, and
     * the download carries on the moment it is allowed. Refused, it says where
     * the setting lives -- Android stops showing the prompt after a refusal
     * with "Don't ask again", and a download that silently does nothing would
     * look broken.
     */
    private var waitingDownload: FileEntry? = null
    private val askStorage = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val entry = waitingDownload ?: return@registerForActivityResult
        waitingDownload = null
        if (granted) download(entry)
        else Toast.makeText(
            this,
            "Saving to Downloads needs storage access on this version of Android. " +
                "Allow it in Settings > Apps > CloudHub > Permissions.",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** Where the camera was told to write; consumed when it reports success. */
    private var captureUri: Uri? = null

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        finishCapture(ok)
    }

    private val recordVideo = registerForActivityResult(ActivityResultContracts.CaptureVideo()) { ok ->
        finishCapture(ok)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        queue = UploadQueue(this)
        // Only a new launch carries new files. The same intent comes back when
        // Android rebuilds the activity -- a language or font size changed, the
        // process killed in the background -- and when the task is reopened
        // from Recents, and each of those used to queue the shared files again.
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) takeSharedFiles(intent)

        // Edge to edge, so the sign-in gradient runs behind the status bar
        // rather than stopping under a band of solid colour. Every other
        // screen is a Scaffold, which pads for the system bars itself.
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            // Read before the theme is applied, because it decides the theme.
            var theme by remember { mutableStateOf(ThemeChoice.of(app.settings.themeChoice)) }

            CloudHubTheme(theme) {
                // The theme the app is really in: the phone's, unless Settings
                // overrides it. The bar icons used to follow the phone either
                // way, so a forced dark theme on a light phone had dark icons
                // on a dark bar.
                val dark = ThemeChoice.resolve(theme, androidx.compose.foundation.isSystemInDarkTheme())

                val model: FilesViewModel = viewModel(factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>) =
                        FilesViewModel(app.api, SettingsViewMemory(app.settings)) as T
                })
                val signIn: SignInViewModel = viewModel(
                    key = "sign-in",
                    factory = object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>) = SignInViewModel(app.api) as T
                    },
                )
                val twoFactor: TwoFactorModel = viewModel(
                    key = "two-factor",
                    factory = object : ViewModelProvider.Factory {
                        @Suppress("UNCHECKED_CAST")
                        override fun <T : ViewModel> create(modelClass: Class<T>) = TwoFactorModel(app.api) as T
                    },
                )

                /*
                 * Where the app is, and how it got there.
                 *
                 * A stack rather than a single value, because Back has to
                 * return you to the screen you came from: opening Storage from
                 * Settings and pressing Back used to drop you at the file list,
                 * having forgotten Settings entirely. The rules for what Back
                 * does from any given place are in ui/BackRules.kt.
                 */
                val stack = remember {
                    mutableStateListOf<Screen>(
                        if (app.settings.serverUrl.isNullOrBlank()) Screen.Setup else Screen.Restoring
                    )
                }
                val screen = stack.last()

                /*
                 * Transparent bars mean the icons have to be told which way to
                 * contrast; without this they are white on a near-white
                 * background in light mode and invisible.
                 *
                 * The photo viewer and the player draw on black whatever the
                 * theme, so over them the icons are always light -- dark ones
                 * were all but invisible there in light mode.
                 */
                val onBlack = screen is Screen.Images || screen is Screen.Play
                LaunchedEffect(dark, onBlack) {
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark && !onBlack
                        isAppearanceLightNavigationBars = !dark && !onBlack
                    }
                }

                /** Open a screen, remembering the one it was opened from. */
                fun go(next: Screen) {
                    val updated = BackRules.pushed(stack.toList(), next)
                    stack.clear(); stack.addAll(updated)
                }
                /** Back: to the previous screen, or nothing if this is the first. */
                fun back() {
                    val updated = BackRules.popped(stack.toList())
                    stack.clear(); stack.addAll(updated)
                }
                /** Sign in, sign out, change server: a new beginning, no history. */
                fun reset(next: Screen) {
                    stack.clear(); stack.add(next)
                }
                var sharing by remember { mutableStateOf<FileEntry?>(null) }
                /*
                 * The file a viewer was closed on, so the list comes back to
                 * it. Swiping through thirty photos and pressing Back should
                 * land on the last one looked at, not the one opened.
                 */
                var reveal by remember { mutableStateOf<String?>(null) }
                val state by model.state.collectAsState()

                /**
                 * Open a file where it belongs: photos in the viewer, swiping
                 * through the others beside it -- the folder's, or the
                 * favorites' when opened from there -- and sound and video in
                 * the player.
                 */
                fun openFile(entry: FileEntry, siblings: List<FileEntry>) {
                    when (entry.kind) {
                        FileEntry.Kind.IMAGE -> {
                            val images = siblings.filter { it.kind == FileEntry.Kind.IMAGE }
                            go(Screen.Images(images, images.indexOfFirst { it.path == entry.path }))
                        }
                        FileEntry.Kind.VIDEO, FileEntry.Kind.AUDIO -> go(Screen.Play(entry))
                        // Anything with no viewer of its own is handed to
                        // whatever app on the phone does handle it, which is
                        // not a screen of ours to go back from.
                        else -> openExternally(entry)
                    }
                }

                // Straight to the files if the stored session is still good.
                //
                // Resolved from Restoring rather than from SignIn: rendering
                // the sign-in screen first meant a launch that was already
                // signed in flashed a half-animated login form on its way past.
                //
                // A session whose password was right and whose texted code is
                // still awaited -- the app was closed while the code was being
                // fetched from the messages app -- carries on at the code.
                LaunchedEffect(Unit) {
                    if (screen is Screen.Restoring) {
                        val status = runCatching { withContext(Dispatchers.IO) { app.api.status() } }.getOrNull()
                        val waiting = status?.twoFactor
                        if (status?.authenticated == true) { reset(Screen.Files); model.start() }
                        else if (waiting != null) { signIn.resume(waiting); reset(Screen.SignIn) }
                        else reset(Screen.SignIn)
                    }
                }

                LaunchedEffect(state.path) { uploadTarget = state.path }

                // The session ended under the app (see FilesState.signedOut):
                // back to sign-in, which asks for the code too if the account
                // now wants one, instead of a file list that cannot load.
                LaunchedEffect(state.signedOut) {
                    if (state.signedOut && screen !is Screen.SignIn && screen !is Screen.Setup) {
                        app.client.forgetSession()
                        app.settings.signOut()
                        signIn.reset()
                        reset(Screen.SignIn)
                        Toast.makeText(this@MainActivity, "Your session ended. Sign in again.", Toast.LENGTH_LONG).show()
                    }
                }

                /*
                 * One handler for the whole app, consulted before Android's
                 * own. Disabled at the root, which is what lets the system
                 * close the app normally -- including the predictive-back
                 * animation on Android 13 and up. The player registers its own
                 * while fullscreen; a nested handler is asked first, so
                 * un-maximising still wins over leaving the video.
                 */
                val outcome = BackRules.next(
                    BackRules.Where(
                        depth = stack.size,
                        onFiles = screen is Screen.Files,
                        selection = state.selected.size,
                        searching = state.filtering,
                        folder = state.path,
                    )
                )
                BackHandler(enabled = outcome != BackRules.Outcome.LEAVE_THE_APP) {
                    when (outcome) {
                        BackRules.Outcome.CLEAR_SELECTION -> model.clearSelection()
                        BackRules.Outcome.CLEAR_SEARCH -> model.clearSearch()
                        BackRules.Outcome.GO_UP_A_FOLDER -> model.open(BackRules.parentOf(state.path))
                        BackRules.Outcome.PREVIOUS_SCREEN -> back()
                        // Never reached: the handler is disabled for this.
                        BackRules.Outcome.LEAVE_THE_APP -> Unit
                    }
                }

                /*
                 * Keeps each screen's state while you are on another one.
                 *
                 * A list's scroll position belongs to the composable that owns
                 * it, and opening a video takes that composable out of the
                 * composition -- so scrolling to the fortieth clip, watching
                 * it, and coming back put you at the first. The holder keeps
                 * the drawer of saved state per screen key and hands it back
                 * on return, which is what a navigation library would do here.
                 */
                val screenState = rememberSaveableStateHolder()
                /*
                 * A popped screen's state is finished with.
                 *
                 * Kept, it outranks the arguments the screen is next opened
                 * with: the viewer remembers which photo is on show, so
                 * opening the next photo restored the page from last time and
                 * showed the previous photo. Done after composition rather
                 * than in back(), because the screen on its way out saves its
                 * state as it is disposed -- removing it first would simply be
                 * undone.
                 */
                val known = remember { mutableSetOf<String>() }
                LaunchedEffect(stack.map { it.key }) {
                    val live = stack.map { it.key }.toSet()
                    BackRules.forgotten(known, live).forEach { screenState.removeState(it) }
                    known.clear()
                    known.addAll(live)
                }
                // A signed-out session's screens are not worth restoring into
                // the next one's, and could show the previous account's place.
                LaunchedEffect(state.user?.username) {
                    if (state.user == null) screenState.removeState(Screen.Files.key)
                }
                // Photos already on the server get thumbnails in the
                // background, asked for by an account that may run the scan.
                // Kept if one is going, so every start costs at most one
                // request that does nothing.
                LaunchedEffect(state.user?.username, state.canWrite) {
                    if (state.canWrite) ThumbnailScanWorker.enqueue(this@MainActivity)
                }

                screenState.SaveableStateProvider(screen.key) {
                when (val current = screen) {
                    is Screen.Setup -> SetupScreen(
                        api = app.api,
                        initial = app.settings.serverUrl,
                        onTrust = { app.pins.trust(it) },
                        onReady = { app.useServer(it); signIn.reset(); reset(Screen.SignIn) },
                    )

                    is Screen.Restoring -> RestoringScreen()

                    is Screen.SignIn -> SignInScreen(
                        model = signIn,
                        serverUrl = app.settings.serverUrl.orEmpty(),
                        rememberedUsername = app.settings.rememberedUsername,
                        onSignedIn = { username, remember ->
                            app.settings.rememberedUsername = if (remember) username else null
                            signIn.takeRecoveryNotice()?.let {
                                Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                            }
                            reset(Screen.Files)
                            model.start()
                            UploadWorker.enqueue(this@MainActivity)
                        },
                        onChangeServer = { go(Screen.Setup) },
                    )

                    is Screen.Files -> FilesScreen(
                        api = app.api,
                        model = model,
                        onOpenFile = { entry -> openFile(entry, state.visible) },
                        onOpenTrash = { go(Screen.Trash) },
                        onOpenStorage = { go(Screen.Storage) },
                        onOpenDuplicates = { go(Screen.Duplicates) },
                        onOpenSettings = { go(Screen.SettingsScreen) },
                        onOpenFavorites = { go(Screen.Favorites) },
                        onSignOut = {
                            lifecycleScope.launch {
                                runCatching { withContext(Dispatchers.IO) { app.api.logout() } }
                                app.client.forgetSession()
                                app.settings.signOut()
                                signIn.reset()
                                reset(Screen.SignIn)
                            }
                        },
                        onPickMedia = {
                            pickMedia.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        },
                        onPickFile = { pickFiles.launch("*/*") },
                        onTakePhoto = { startCapture("jpg") { takePhoto.launch(it) } },
                        onRecordVideo = { startCapture("mp4") { recordVideo.launch(it) } },
                        onDownload = { download(it) },
                        onShare = { sharing = it },
                        onAddSubtitle = { video, uri, name -> attachSubtitle(video, uri, name) },
                        onDismissUploadFailures = { queue.clearFailures() },
                        revealPath = reveal,
                        onRevealed = { reveal = null },
                    )

                    is Screen.Favorites -> FavoritesScreen(
                        api = app.api,
                        model = model,
                        onOpenFile = ::openFile,
                        onShowInFolder = { entry ->
                            // The folder is asked for first, so the list is
                            // already on its way -- and the file is looked for
                            // in it -- by the time the Files screen is back.
                            model.open(BackRules.parentOf(entry.path))
                            reveal = entry.path
                            back()
                        },
                        onDownload = { download(it) },
                        onShare = { sharing = it },
                        onBack = { back() },
                    )

                    is Screen.Duplicates -> DuplicatesScreen(
                        api = app.api,
                        canWrite = state.canWrite,
                        onBack = { back(); model.refresh() },
                    )

                    is Screen.Storage -> StorageScreen(
                        api = app.api,
                        onBack = { back() },
                    )

                    is Screen.SettingsScreen -> SettingsScreen(
                        api = app.api,
                        settings = app.settings,
                        user = state.user,
                        appVersion = remember { appVersion() },
                        /*
                         * Measured once per visit, off the main thread. Walking
                         * the image caches is a stat of every file in them --
                         * tens of thousands, for a full thumbnail cache -- and
                         * it ran during composition, again on every
                         * recomposition: each step of the thumbnail scan
                         * reported to this screen stalled it.
                         */
                        usage = produceState<DeviceUsage?>(null) {
                            value = withContext(Dispatchers.IO) {
                                DeviceUsage(
                                    queuedUploads = queue.all().size,
                                    cacheBytes = thumbnailCacheBytes(),
                                    videoCacheBytes = MediaCache.sizeBytes(this@MainActivity),
                                )
                            }
                        }.value,
                        theme = theme,
                        onTheme = { theme = it; app.settings.themeChoice = it.name },
                        // Through the model, so the folder you go back to is
                        // already in the view just chosen.
                        grid = state.grid,
                        onGrid = { model.setGrid(it) },
                        preview = state.preview,
                        onPreview = { model.setPreviewSize(it) },
                        thumbnailStatus = rememberThumbnailStatus(app.api, app.settings),
                        onPrepareThumbnails = if (state.canWrite) {
                            { ThumbnailScanWorker.enqueue(this@MainActivity, restart = true) }
                        } else null,
                        // Off the main thread: emptying a cache deletes every file in it.
                        onClearCache = { lifecycleScope.launch(Dispatchers.IO) { clearThumbnailCache() } },
                        onClearVideoCache = { lifecycleScope.launch(Dispatchers.IO) { MediaCache.clear(this@MainActivity) } },
                        onChangeServer = { go(Screen.Setup) },
                        onOpenStorage = { go(Screen.Storage) },
                        onOpenDuplicates = { go(Screen.Duplicates) },
                        onOpenTwoFactor = { go(Screen.TwoFactor) },
                        onSignOut = {
                            lifecycleScope.launch {
                                runCatching { withContext(Dispatchers.IO) { app.api.logout() } }
                                app.client.forgetSession()
                                app.settings.signOut()
                                signIn.reset()
                                reset(Screen.SignIn)
                            }
                        },
                        onBack = { back() },
                    )

                    is Screen.TwoFactor -> TwoFactorScreen(
                        model = twoFactor,
                        username = state.user?.username,
                        server = displayServer(app.api.baseUrl),
                        onBack = { back() },
                    )

                    is Screen.Trash -> TrashScreen(
                        api = app.api,
                        canWrite = state.canWrite,
                        onBack = { back(); model.refresh() },
                    )

                    is Screen.Images -> ImageViewer(
                        api = app.api, images = current.images, startAt = current.index,
                        onBack = { photo -> reveal = photo; back() },
                        favorites = state.favorites,
                        onToggleFavorite = model::toggleFavorite,
                        canWrite = state.canWrite,
                        onDownload = { download(it) },
                        onShareLink = { sharing = it },
                        // A rename or delete in the viewer changes the folder,
                        // and can move a star.
                        onFilesChanged = { model.refresh() },
                    )

                    is Screen.Play -> PlayerScreen(
                        api = app.api, client = app.client, settings = app.settings,
                        entry = current.entry,
                        onBack = { reveal = current.entry.path; back() },
                        favorite = current.entry.path in state.favorites,
                        onToggleFavorite = { model.toggleFavorite(current.entry) },
                    )
                }
                }

                sharing?.let { entry ->
                    ShareDialog(
                        api = app.api, entry = entry,
                        onDismiss = { sharing = null },
                        onCopy = { url ->
                            copyToClipboard(url)
                            Toast.makeText(this@MainActivity, "Link copied", Toast.LENGTH_SHORT).show()
                            sharing = null
                        },
                    )
                }
            }
        }
    }

    /*
     * Media open behind the home screen is not being watched. Uploads yield
     * to a photo or a film on screen (see UploadPacing); left open when the
     * app was put away, the viewer held them at a crawl until it was closed.
     */
    override fun onStart() {
        super.onStart()
        ForegroundMedia.shown(true)
    }

    override fun onStop() {
        ForegroundMedia.shown(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeSharedFiles(intent)
    }

    /* ---- what settings reports ------------------------------------------- */

    private fun appVersion(): String = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        "${info.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)})"
    }.getOrDefault("unknown")

    /**
     * What Coil's disk caches are holding: thumbnails, and the photos opened
     * full size, which keep a cache of their own (see CloudHubApp.thumbnails).
     *
     * Measured rather than tracked: the loaders write to them in the background
     * and nothing else here would know when they grew.
     */
    private fun thumbnailCacheBytes(): Long = runCatching {
        listOf("image_cache", "thumbnail_cache").sumOf { dir ->
            java.io.File(cacheDir, dir).walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        }
    }.getOrDefault(0L)

    /**
     * Empty the loader the app actually draws with.
     *
     * This used to ask newImageLoader() for a fresh loader each time -- which
     * cleared that new loader's memory cache, empty by definition, and opened a
     * second disk cache over the same folder as the real one's. The thumbnails
     * on screen stayed in memory, and two caches shared one journal.
     */
    // Coil 2 still marks its disk cache experimental; deliberately used, as in LocalCopies.
    @OptIn(coil.annotation.ExperimentalCoilApi::class)
    private fun clearThumbnailCache() {
        val loader = imageLoader
        runCatching { loader.diskCache?.clear() }
        runCatching { app.thumbnails.diskCache?.clear() }
        // One memory cache, shared by both loaders.
        runCatching { loader.memoryCache?.clear() }
    }

    /* ---- camera ----------------------------------------------------------- */

    /**
     * Point the camera app at a file of ours and launch it.
     *
     * The full-resolution frame is written to a FileProvider URI rather than
     * returned as an extra: an Intent extra can only carry a thumbnail, and a
     * 150px photo is not worth uploading. Neither capture needs the CAMERA
     * permission, and recording needs no RECORD_AUDIO either -- the camera app
     * owns the capture and holds its own permissions.
     */
    private fun startCapture(extension: String, launch: (Uri) -> Unit) {
        val uri = try {
            val dir = java.io.File(cacheDir, "captures").apply { mkdirs() }
            val file = java.io.File(dir, "capture-${System.currentTimeMillis()}.$extension")
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not prepare the camera: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        captureUri = uri
        runCatching { launch(uri) }.onFailure {
            captureUri = null
            Toast.makeText(this, "No camera app is available", Toast.LENGTH_LONG).show()
        }
    }

    /** Queue what the camera wrote, or clean up after a cancelled capture. */
    private fun finishCapture(ok: Boolean) {
        val uri = captureUri ?: return
        captureUri = null
        if (ok) enqueue(listOf(uri)) else deleteCapture(uri)
    }

    private fun deleteCapture(uri: Uri) {
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: return
        runCatching { java.io.File(java.io.File(cacheDir, "captures"), name).delete() }
    }

    /** The file behind a URI this app gave the camera, or null for anything else. */
    private fun captureFileOf(uri: Uri): java.io.File? {
        if (uri.scheme != "content" || uri.authority != "$packageName.fileprovider") return null
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "captures") return null
        val dir = java.io.File(cacheDir, "captures")
        return java.io.File(dir, segments[1]).takeIf { it.isFile && it.parentFile == dir }
    }

    /* ---- uploads --------------------------------------------------------- */

    /** Files handed over by the Android share sheet. */
    private fun takeSharedFiles(intent: Intent?) {
        val uris = when (intent?.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) enqueue(uris)
    }

    private fun enqueue(uris: List<Uri>) {
        lifecycleScope.launch(Dispatchers.IO) {
            var queued = 0
            var full: StageResult.NoRoom? = null
            var unreadable = 0
            for (uri in uris) {
                // A photo or clip just taken is already this app's file: moved
                // into the queue, not copied -- no second copy of a long video
                // to find room for, and none left behind in the cache, where
                // every capture used to stay after its upload.
                val capture = captureFileOf(uri)
                val name = capture?.name ?: displayName(uri)
                val staged = if (capture != null) UploadWorker.adopt(this@MainActivity, capture, name)
                    else UploadWorker.stage(this@MainActivity, uri, name)
                when (staged) {
                    is StageResult.Staged -> {
                        queue.add(staged.upload.copy(name = name, targetPath = uploadTarget))
                        queued++
                    }
                    is StageResult.NoRoom -> full = staged
                    StageResult.Unreadable -> unreadable++
                }
            }
            withContext(Dispatchers.Main) {
                if (queued > 0) {
                    requestNotificationsOnce()
                    UploadWorker.enqueue(this@MainActivity)
                    Toast.makeText(this@MainActivity,
                        if (queued == 1) "1 file queued for upload" else "$queued files queued for upload",
                        Toast.LENGTH_SHORT).show()
                }
                // Space is the actionable failure, so it is the one that is
                // named; "nothing could be read" would send you looking in the
                // wrong place entirely.
                full?.let {
                    val needed = if (it.needed >= 0) humanBytes(it.needed) else "that file"
                    Toast.makeText(this@MainActivity,
                        "Not enough space on this phone: $needed to copy, ${humanBytes(it.free)} free",
                        Toast.LENGTH_LONG).show()
                }
                if (full == null && unreadable > 0 && queued == 0) {
                    Toast.makeText(this@MainActivity, "Nothing could be read from that", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Put a chosen subtitle file next to its video.
     *
     * An ordinary upload with the name decided for it: there is no subtitle
     * endpoint, because a subtitle is found by sitting beside the film under
     * the right name. It goes through the same queue as everything else, so it
     * survives the app being closed and shows in the upload tracker like any
     * other file.
     */
    private fun attachSubtitle(video: FileEntry, uri: Uri, name: String) {
        val folder = video.path.substringBeforeLast('/', "").ifEmpty { "/" }
        lifecycleScope.launch(Dispatchers.IO) {
            val result = UploadWorker.stage(this@MainActivity, uri, name)
            withContext(Dispatchers.Main) {
                when (result) {
                    is StageResult.Staged -> {
                        queue.add(result.upload.copy(name = name, targetPath = folder))
                        UploadWorker.enqueue(this@MainActivity)
                        Toast.makeText(this@MainActivity, "Adding $name", Toast.LENGTH_SHORT).show()
                    }
                    is StageResult.NoRoom -> Toast.makeText(
                        this@MainActivity, "Not enough space on this phone", Toast.LENGTH_LONG).show()
                    StageResult.Unreadable -> Toast.makeText(
                        this@MainActivity, "That file could not be read", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return uri.lastPathSegment ?: "shared-${System.currentTimeMillis()}"
    }

    /* ---- downloads -------------------------------------------------------- */

    private fun download(entry: FileEntry) {
        if (DownloadRules.needsStoragePermission(android.os.Build.VERSION.SDK_INT) &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            waitingDownload = entry
            askStorage.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        Toast.makeText(this, "Downloading ${entry.name}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val message = try {
                val saved = app.api.openDownload(entry.path).use { body ->
                    saveToDownloads(this@MainActivity, entry.name, body.byteStream())
                }
                // The name it was saved under, which is not this one when that was taken.
                "Saved $saved to Downloads"
            } catch (e: Exception) {
                "Could not download ${entry.name}: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Files being fetched to open, so a second tap does not fetch one twice. */
    private val opening = mutableSetOf<String>()

    /**
     * Hand a file with no viewer here -- a PDF, a text file, a document -- to
     * an app that has one.
     *
     * It used to hand over the file's address on the server, which no other
     * app can open: every request needs this app's session, and a server with
     * its own certificate is trusted by this app alone. So a PDF opened a
     * browser at a sign-in error. The file is fetched first, and offered
     * read-only through the app's FileProvider, as a shared photo is.
     */
    private fun openExternally(entry: FileEntry) {
        if (!opening.add(entry.path)) return
        val free = runCatching { cacheDir.usableSpace }.getOrDefault(0L)
        if (!StagingSpace.hasRoom(free, entry.size)) {
            opening.remove(entry.path)
            Toast.makeText(this, "Not enough space on this phone to open ${entry.name}", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Opening ${entry.name}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val uri = LocalCopies.copyOf(this@MainActivity, app.api, entry, cachedAs = null)
                startActivity(LocalCopies.viewIntent(uri, entry))
            } catch (e: CancellationException) {
                throw e
            } catch (e: android.content.ActivityNotFoundException) {
                Toast.makeText(this@MainActivity, "No app on this phone opens ${entry.name}", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Could not open ${entry.name}: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                opening.remove(entry.path)
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("CloudHub", text))
    }

    private companion object {
        /** The photo picker's own ceiling; asking for more than it allows throws. */
        const val MAX_PICKED = 30
    }
}

/**
 * Stream into the device's Downloads folder without buffering the whole file,
 * and say what it was saved as.
 *
 * Android 10 and up go through MediaStore, which needs no permission. Older
 * versions have no Downloads collection, so the file is written to the folder
 * directly -- which is what WRITE_EXTERNAL_STORAGE, declared for them alone,
 * is for. Either way a download that fails part-way leaves nothing behind:
 * half a file in Downloads looks exactly like the real one.
 */
private fun saveToDownloads(context: Context, name: String, input: java.io.InputStream): String {
    val safe = name.substringAfterLast('/').ifBlank { "download" }
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, safe)
            put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val item = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("The Downloads folder refused the file")
        try {
            resolver.openOutputStream(item)?.use { input.copyTo(it) }
                ?: throw java.io.IOException("The Downloads folder could not be opened")
        } catch (e: Exception) {
            runCatching { resolver.delete(item, null, null) }
            throw e
        }
        values.clear()
        values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(item, values, null, null)
        // MediaStore picks a free name when this one is taken; say which.
        return runCatching {
            resolver.query(item, arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: safe
    } else {
        val dir = android.os.Environment
            .getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("The Downloads folder could not be created")
        // Nothing here picks a free name, and writing to a taken one would
        // replace an earlier download without a word. createNewFile() claims
        // the name as it checks it, so two downloads cannot pick the same one.
        val file = java.io.File(dir, DownloadRules.freeName(safe) { !java.io.File(dir, it).createNewFile() })
        try {
            file.outputStream().use { input.copyTo(it) }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        // Listed by the Downloads app and the gallery only once the media
        // scanner has seen it.
        android.media.MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        return file.name
    }
}
