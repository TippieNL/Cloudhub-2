package nl.tippie.cloudhub.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nl.tippie.cloudhub.data.Settings
import nl.tippie.cloudhub.net.ApiError
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.FileEntry
import nl.tippie.cloudhub.net.User

/** What is on screen, and how it got there. */
data class FilesState(
    val path: String = "/",
    val entries: List<FileEntry> = emptyList(),
    val load: LoadState = LoadState.LOADING,
    /**
     * Why the listing failed, kept until it is retried.
     *
     * Separate from [message], which is transient snackbar feedback for an
     * action ("Renamed", "Moved to trash"). Routing a failed *listing* through
     * the snackbar cleared it a moment later and left the content area showing
     * "This folder is empty" -- a wrong answer stated confidently.
     */
    val loadError: String? = null,
    val message: String? = null,
    val selected: Set<String> = emptySet(),
    val user: User? = null,
    val query: String = "",
    /** Null while browsing; set while showing results from the server. */
    val searchResults: List<FileEntry>? = null,
    val searchTruncated: Boolean = false,
    /**
     * An All folders search is on: asked for, or showing its results. The
     * results are then always the query in the box -- an edit searches again
     * rather than leaving the last query's answer under the new text.
     */
    val searchMode: Boolean = false,
    /** A request for the search is out; the results so far stay on screen. */
    val searching: Boolean = false,
    /** What the server said it examined, for "No matches in the first N files". */
    val searchScanned: Int = 0,
    /** Why the search failed. A failed search is not a failed listing. */
    val searchError: String? = null,
    val sort: Sort = Sort.NAME,
    val grid: Boolean = true,
    /** How big the grid draws its cards; the list is not affected. */
    val preview: PreviewSize = PreviewSize.DEFAULT,
    /**
     * The paths this account has starred.
     *
     * A folder listing does not say -- on the server it touches no database --
     * so this is read once and kept in step with every star and unstar. Held
     * here rather than by the Favorites screen so a star changed anywhere, in
     * the viewer or the player, is right everywhere else too.
     */
    val favorites: Set<String> = emptySet(),
    /** The same, as listing rows, most recently starred first. */
    val favoriteEntries: List<FileEntry> = emptyList(),
    val favoritesLoad: LoadState = LoadState.LOADING,
    val favoritesError: String? = null,
    /**
     * The server no longer knows this session: it timed out, the account was
     * disabled, or two-step verification was turned on from another device
     * and this session had only ever proved the password. Nothing here can
     * work until the account signs in again, so the app goes back to sign-in
     * rather than showing a listing error.
     */
    val signedOut: Boolean = false,
) {
    /** NATURAL is Name with numbers read as numbers: "File 2" before "File 10". */
    enum class Sort {
        NAME, NATURAL, NEWEST, LARGEST;

        companion object {
            /** A saved name back to its sort; anything unrecognised is Name, the default. */
            fun of(name: String?): Sort = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: NAME
        }
    }

    /**
     * What the grid should draw: search results when searching, else the folder.
     *
     * Worked out once per state rather than on every read. The screen reads
     * it several times for each new state -- the grid, the empty-folder check,
     * the scroll restore -- and as a getter each read sorted the folder again.
     *
     * And sorted once per listing, not once per state: the folder is put in
     * order when it or the sort changes, then filtered. Every selection, star
     * and snackbar is a new state, and each one used to sort the whole folder
     * again; typing into the filter sorted it once per letter.
     */
    val visible: List<FileEntry> by lazy {
        val sorted = sortedOnce(searchResults ?: entries, sort)
        if (searchResults != null || query.isBlank()) sorted
        else sorted.filter { it.name.contains(query, ignoreCase = true) }
    }

    val canWrite get() = user?.canWrite == true

    /** True while a filter or a server search is narrowing what is shown. */
    val filtering get() = searchMode || searchResults != null || query.isNotBlank()

    val loading get() = load == LoadState.LOADING

    /** What the content area should draw. */
    val shown: Shown get() = browserState(
        load = load,
        hasEntries = entries.isNotEmpty(),
        hasVisible = visible.isNotEmpty(),
        filtering = filtering,
    )

    companion object {
        fun order(sort: Sort): Comparator<FileEntry> =
            compareByDescending<FileEntry> { it.isDirectory }.thenComparator { a, b ->
                when (sort) {
                    Sort.NAME -> a.name.compareTo(b.name, ignoreCase = true)
                    Sort.NATURAL -> NaturalOrder.compare(a.name, b.name)
                    Sort.NEWEST -> b.modified.compareTo(a.modified)
                    Sort.LARGEST -> b.size.compareTo(a.size)
                }
            }

        /** The last listing put in order: the list it was made from, by identity, and the sort. */
        private class Sorted(val source: List<FileEntry>, val sort: Sort, val result: List<FileEntry>)

        @Volatile private var lastSorted: Sorted? = null

        /**
         * [source] in [sort]'s order, reusing the last answer for the same list.
         *
         * By identity, not equality: a state copied for anything else carries
         * the very same list, and comparing two folders' worth of rows to find
         * that out would cost what the sort does. One path once only -- the
         * list is keyed by path, and a path shown twice would crash it.
         */
        internal fun sortedOnce(source: List<FileEntry>, sort: Sort): List<FileEntry> {
            lastSorted?.let { if (it.source === source && it.sort == sort) return it.result }
            val result = source.distinctBy { it.path }.sortedWith(order(sort))
            lastSorted = Sorted(source, sort, result)
            return result
        }
    }
}

/**
 * Where the files screen keeps its sort, its grid-or-list and the size of its
 * previews between launches.
 *
 * An interface so the model can be built with nothing Android underneath it:
 * the app hands it [SettingsViewMemory], a test an [InMemoryViewMemory].
 */
interface ViewMemory {
    var sort: FilesState.Sort
    var grid: Boolean
    var preview: PreviewSize
}

/** Kept in the app's preferences, as the web app keeps them in localStorage. */
class SettingsViewMemory(private val settings: Settings) : ViewMemory {
    override var sort: FilesState.Sort
        get() = FilesState.Sort.of(settings.sortChoice)
        set(value) { settings.sortChoice = value.name }
    override var grid: Boolean
        get() = settings.gridView
        set(value) { settings.gridView = value }
    override var preview: PreviewSize
        get() = PreviewSize.of(settings.previewSize)
        set(value) { settings.previewSize = value.name }
}

/** Kept only as long as it exists: the default, and what the tests use. */
class InMemoryViewMemory(
    override var sort: FilesState.Sort = FilesState.Sort.NAME,
    override var grid: Boolean = true,
    override var preview: PreviewSize = PreviewSize.DEFAULT,
) : ViewMemory

class FilesViewModel(
    private val api: CloudHubApi,
    private val memory: ViewMemory = InMemoryViewMemory(),
) : ViewModel() {

    // Opened the way it was left, rather than back at Name and the grid.
    private val _state = MutableStateFlow(FilesState(sort = memory.sort, grid = memory.grid, preview = memory.preview))
    val state: StateFlow<FilesState> = _state.asStateFlow()

    fun start() {
        // A new sign-in, possibly as somebody else: the last account's stars
        // must not decorate this one's files while the real ones load.
        _state.update { it.copy(favorites = emptySet(), favoriteEntries = emptyList()) }
        // And whatever ended the last session is over.
        _state.update { it.copy(signedOut = false) }
        viewModelScope.launch {
            runCatching { api.status() }
                .onSuccess { _state.update { s -> s.copy(user = it.user) } }
            open("/")
            loadFavorites()
            // What the config says about thumbnails goes into every thumbnail
            // URL from now on, and is kept for the next launch's first screen.
            runCatching { api.config() }
        }
    }

    /** The listing being fetched, so a newer one can cancel it before its answer lands. */
    private var listJob: Job? = null

    /**
     * The folder asked for last: the one on screen, or the one on its way.
     *
     * [FilesState.path] changes only once a listing arrives -- the list's
     * scroll memory depends on that -- so Retry and refresh ask for this
     * instead. Going by the path, Retry after a folder failed to load
     * reloaded the folder you had left, and a refresh during a slow load
     * replaced the folder on its way with the previous one.
     */
    private var target: String = "/"

    fun open(path: String) {
        // Leaving for a folder -- a search result's, or any other -- ends the search.
        endSearch()
        target = path
        // Two folders opened in quick succession raced, and the slower answer
        // won: tap a folder, go back up, and the folder could land on screen
        // after its parent. Only the last folder asked for may arrive.
        listJob?.cancel()
        listJob = viewModelScope.launch {
            // Entries are dropped when moving to a different folder so the
            // skeleton appears; a refresh of the same folder keeps them, and
            // keeps what is on screen.
            val movingOn = path != _state.value.path
            _state.update {
                it.copy(
                    load = LoadState.LOADING, loadError = null, selected = emptySet(),
                    entries = if (movingOn) emptyList() else it.entries,
                )
            }
            try {
                val entries = api.list(path)
                VideoThumbnails.forgetContributions()
                PhotoThumbnails.forgetContributions()
                _state.update { it.copy(path = path, entries = entries, load = LoadState.READY) }
            } catch (e: CancellationException) {
                // Replaced by a newer folder: that one says what is on screen.
                throw e
            } catch (e: ApiError) {
                // A folder can be renamed or deleted between visits. Falling
                // back to the root beats an empty screen with no explanation.
                if (path != "/" && e.status == 404) {
                    _state.update { it.copy(message = "That folder is no longer there") }
                    open("/")
                } else if (e.isUnauthorized) {
                    _state.update { it.copy(path = path, load = LoadState.FAILED, loadError = e.message, signedOut = true) }
                } else {
                    // The failure is this folder's: its name above the error,
                    // and Up and Back go from here, as they would had it loaded.
                    _state.update { it.copy(path = path, load = LoadState.FAILED, loadError = e.message) }
                }
            } catch (e: Exception) {
                _state.update {
                    it.copy(path = path, load = LoadState.FAILED, loadError = e.message ?: "Could not reach the server")
                }
            }
        }
    }

    /**
     * The folder again, and the favorites with it: refresh follows every
     * rename, move and delete, and each of those can change a starred path.
     */
    fun refresh() {
        open(target)
        loadFavorites()
    }

    /** After a failure: back to the skeleton, and try the same folder again. */
    fun retry() = open(target)

    /** The search running now, so a newer one can cancel it before its answer lands. */
    private var searchJob: Job? = null

    /**
     * Typing filters the folder on screen, until All folders has been asked
     * for. From then on an edit searches all folders again, once typing
     * pauses; it used to leave the last query's results under the new text,
     * with the All folders button gone, so a second search looked broken.
     */
    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        if (!_state.value.searchMode) return
        if (SearchRules.canSearch(query)) runSearch(SearchRules.DEBOUNCE_MS)
        else endSearch()
    }

    /** All folders: the explicit search, from the button or the keyboard. */
    fun searchEverywhere() {
        if (!SearchRules.canSearch(_state.value.query)) {
            _state.update { it.copy(message = "Enter at least two characters") }
            return
        }
        runSearch(0)
    }

    /**
     * Ask the server, slice by slice, while it says there is more.
     *
     * The folder stays on screen until the first answer arrives. A search
     * that is replaced -- by an edit, another tap, leaving the folder -- is
     * cancelled, so a slow older answer can never land on top of a newer one.
     */
    private fun runSearch(debounceMs: Long) {
        searchJob?.cancel()
        _state.update { it.copy(searchMode = true, searching = true, searchError = null) }
        searchJob = viewModelScope.launch {
            if (debounceMs > 0) delay(debounceMs)
            val query = _state.value.query.trim()
            var scanned = -1
            var slices = 0
            try {
                while (true) {
                    val found = api.search(query, SearchRules.SCOPE, SearchRules.SLICE_MS)
                    slices++
                    val more = SearchRules.shouldContinue(found, scanned, slices)
                    _state.update {
                        it.copy(searchResults = found.results, searchTruncated = found.truncated,
                            searchScanned = found.scanned, searching = more, selected = emptySet())
                    }
                    if (!more) break
                    scanned = found.scanned
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(searching = false, searchError = e.message ?: "Could not reach the server") }
            }
        }
    }

    private fun endSearch() {
        searchJob?.cancel()
        searchJob = null
        _state.update {
            it.copy(searchMode = false, searching = false, searchResults = null,
                searchTruncated = false, searchScanned = 0, searchError = null)
        }
    }

    fun clearSearch() {
        endSearch()
        _state.update { it.copy(query = "") }
    }

    fun toggleSelected(path: String) = _state.update {
        it.copy(selected = if (path in it.selected) it.selected - path else it.selected + path)
    }

    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }

    /*
     * Saved as they are chosen, here rather than by each control: the menu,
     * the bar's toggle and the Settings switch all come through these, so
     * none of them can change the view without it being remembered.
     */
    fun setSort(sort: FilesState.Sort) {
        _state.update { it.copy(sort = sort) }
        memory.sort = sort
    }

    fun setGrid(grid: Boolean) {
        _state.update { it.copy(grid = grid) }
        memory.grid = grid
    }

    /** The menu's and Settings' choice of size, remembered like the two above. */
    fun setPreviewSize(size: PreviewSize) {
        _state.update { it.copy(preview = size) }
        memory.preview = size
    }

    /**
     * A pinch: [steps] sizes larger (positive) or smaller (negative), stopping
     * at either end. Answers whether the size changed, so a pinch at the end
     * of the range is not felt as a step that did nothing.
     */
    fun resizePreviews(steps: Int): Boolean {
        val now = _state.value.preview
        val next = now.stepped(steps)
        if (next == now) return false
        setPreviewSize(next)
        return true
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    /* ---- favorites -------------------------------------------------------- */

    /**
     * One favorites request at a time, in the order they were made.
     *
     * Two taps are two requests, and on separate connections the server could
     * see the unstar before the star. And a listing fetched while a star is on
     * its way describes the server before that star -- painted over the screen
     * it would put back a file just unstarred.
     */
    private val favoriteTraffic = Mutex()

    /** Bumped by every star and unstar, so a listing can tell it is out of date. */
    private var favoriteEdits = 0

    fun loadFavorites() {
        viewModelScope.launch {
            _state.update { it.copy(favoritesLoad = LoadState.LOADING, favoritesError = null) }
            val edits = favoriteEdits
            try {
                val listing = favoriteTraffic.withLock { api.favorites() }
                // A star changed while this was being fetched. Ask again: the
                // next request queues behind that star's, so it will include it.
                if (edits != favoriteEdits) {
                    loadFavorites()
                    return@launch
                }
                _state.update {
                    it.copy(
                        favoriteEntries = listing.favorites,
                        favorites = listing.favorites.map { entry -> entry.path }.toSet(),
                        favoritesLoad = LoadState.READY,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(favoritesLoad = LoadState.FAILED, favoritesError = e.message ?: "Could not reach the server")
                }
            }
        }
    }

    /**
     * Star or unstar a file.
     *
     * The star changes at once -- it is the whole of the feedback, and a star
     * that waits on the network feels broken -- and is put back, with the
     * reason, if the server refuses.
     */
    fun toggleFavorite(entry: FileEntry) {
        if (entry.isDirectory) return
        val starring = entry.path !in _state.value.favorites
        favoriteEdits++
        _state.update { it.withFavorite(entry, starring) }
        viewModelScope.launch {
            try {
                favoriteTraffic.withLock {
                    if (starring) api.addFavorite(entry.path) else api.removeFavorite(entry.path)
                }
            } catch (e: Exception) {
                _state.update { it.withFavorite(entry, !starring).copy(message = e.message ?: "That did not work") }
                // Where it sat in the list is the server's to say again.
                loadFavorites()
            }
        }
    }

    private fun FilesState.withFavorite(entry: FileEntry, starred: Boolean) = copy(
        favorites = if (starred) favorites + entry.path else favorites - entry.path,
        favoriteEntries = FavoriteRules.afterToggle(favoriteEntries, entry, starred),
    )

    /* ---- actions -------------------------------------------------------- */

    fun makeFolder(name: String) = act {
        api.makeFolder(joinPath(_state.value.path, name))
        "Folder created"
    }

    fun rename(entry: FileEntry, newName: String) {
        // Confirming the prompt unchanged is not a rename, as in the web client.
        if (!isRename(entry.name, newName)) return
        act {
            val result = api.rename(entry.path, joinPath(entry.path.substringBeforeLast('/', ""), newName))
            // The server picks a free name when the one asked for is taken, and
            // says so; a bare "Renamed" hid that the file now has another name.
            result.message.ifBlank { "Renamed" }
        }
    }

    fun delete(paths: List<String>) = act {
        var trashed = false
        for (path in paths) trashed = api.delete(path).trashed || trashed
        if (trashed) "Moved to trash" else "Deleted"
    }

    fun move(paths: List<String>, destination: String) = relocate(paths, destination, moving = true)

    fun copy(paths: List<String>, destination: String) = relocate(paths, destination, moving = false)

    private fun relocate(paths: List<String>, destination: String, moving: Boolean) {
        viewModelScope.launch {
            try {
                val result = if (moving) api.move(paths, destination) else api.copy(paths, destination)
                // Per-item failures are reported, never rounded to "done".
                val note = if (result.failed.isEmpty()) {
                    "${result.completed} item${if (result.completed == 1) "" else "s"} " +
                        if (moving) "moved" else "copied"
                } else {
                    "${result.completed} done, ${result.failed.size} failed: ${result.failed.first().message}"
                }
                _state.update { it.copy(message = note, selected = emptySet()) }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message) }
            }
        }
    }

    /**
     * Run an action, then say how it went and show the folder as it is now.
     *
     * [block] returns what to say. It used to return an anonymous object
     * whose message was found by reflection -- invisible to the compiler, and
     * the kind of thing a shrinker renames away without a word.
     */
    private fun act(block: suspend () -> String?) {
        viewModelScope.launch {
            try {
                val note = block()
                _state.update { it.copy(message = note, selected = emptySet()) }
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiError) {
                _state.update { it.copy(message = e.message) }
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message ?: "That did not work") }
            }
        }
    }

    companion object {
        fun joinPath(parent: String, name: String): String =
            if (parent == "/" || parent.isEmpty()) "/$name" else "$parent/$name"

        /** Whether a rename prompt's answer asks for anything at all. */
        fun isRename(current: String, requested: String): Boolean =
            requested.isNotBlank() && requested != current
    }
}
