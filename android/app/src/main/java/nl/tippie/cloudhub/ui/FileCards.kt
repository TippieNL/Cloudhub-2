package nl.tippie.cloudhub.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import nl.tippie.cloudhub.CloudHubApp
import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.FileEntry
import nl.tippie.cloudhub.net.thumbnailVersion

/* -------------------------------------------------------------------------
 * Dimensions the card and its skeleton must agree on.
 *
 * A skeleton that merely resembles the real card is how a crossfade turns
 * into a jump: the placeholder is 4dp shorter, and every row below it shifts
 * when the content lands. These are shared so that cannot happen.
 * ---------------------------------------------------------------------- */

val CARD_CORNER = 18.dp
val CARD_PREVIEW_RATIO = 4f / 3f
val CARD_TEXT_HEIGHT = 58.dp
val ROW_HEIGHT = 68.dp

/** Roughly how tall a grid card is, for sizing the skeleton to the viewport. */
fun cardHeightDp(columnWidthDp: Int): Int =
    (columnWidthDp / CARD_PREVIEW_RATIO).toInt() + CARD_TEXT_HEIGHT.value.toInt()

/**
 * The grid card's shape, filled by whoever is calling.
 *
 * Both the real tile and its skeleton go through here, so the corners, the
 * preview ratio and the text block are defined once. Adding a line to the card
 * changes the placeholder in the same edit.
 */
@Composable
fun FileCardScaffold(
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.surface,
    preview: @Composable BoxScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(CARD_CORNER),
        color = container,
        tonalElevation = 1.dp,
        shadowElevation = 2.dp,
    ) {
        Column {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(CARD_PREVIEW_RATIO)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
                content = preview,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = CARD_TEXT_HEIGHT)
                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 6.dp),
                content = body,
            )
        }
    }
}

/* ---- shimmer ------------------------------------------------------------- */

/**
 * The sweep that makes a placeholder read as loading rather than as broken.
 *
 * One clock for the whole app, provided by the theme ([ProvideShimmer]), so
 * every skeleton block and every thumbnail still on its way sweeps in step.
 * It runs only while a placeholder is on screen: a screen with nothing
 * loading has no animation running at all.
 *
 * Read while drawing, never while composing. The sweep used to be a value read
 * in composition, which recomposed every card on screen on every frame -- and
 * each thumbnail started a sweep of its own, which ran for as long as the
 * thumbnail was on screen, long after its picture had arrived. A grid of
 * thirty photos was thirty recompositions a frame, for ever, while nothing on
 * it moved.
 */
@Stable
class ShimmerClock {
    private val sweep = mutableFloatStateOf(SHIMMER_STILL)

    /** How many placeholders are on screen; the clock runs while there are any. */
    private var drawing by mutableIntStateOf(0)

    /** Where the band is, 0 to 1. Read it inside a draw block, not in composition. */
    val progress: Float get() = sweep.floatValue

    fun join() { drawing++ }

    fun leave() { drawing = (drawing - 1).coerceAtLeast(0) }

    /** Sweeps while anything is drawing it, and sleeps otherwise. */
    suspend fun run() {
        snapshotFlow { drawing > 0 }.collectLatest { active ->
            if (!active) return@collectLatest
            val began = withFrameMillis { it }
            while (true) {
                withFrameMillis { now -> sweep.floatValue = ((now - began) % SWEEP_MS).toFloat() / SWEEP_MS }
            }
        }
    }
}

/** A clock that never runs, for a placeholder drawn outside the theme: a preview, a test. */
val LocalShimmer = staticCompositionLocalOf { ShimmerClock() }

/** The app's one shimmer clock -- held still under Reduce Motion. */
@Composable
fun ProvideShimmer(content: @Composable () -> Unit) {
    val clock = remember { ShimmerClock() }
    val still = LocalReduceMotion.current
    LaunchedEffect(clock, still) { if (!still) clock.run() }
    CompositionLocalProvider(LocalShimmer provides clock, content = content)
}

/** One sweep across a placeholder. */
private const val SWEEP_MS = 1_250L

/** With Reduce Motion on, the band sits still in the middle rather than sweeping. */
private const val SHIMMER_STILL = 0.5f

/**
 * A placeholder block: the base tint, and a soft band moving across it.
 *
 * The brush is built once for the size; each frame only moves it, inside the
 * draw block, so the sweep redraws the block and recomposes nothing.
 */
fun Modifier.shimmer(clock: ShimmerClock, base: Color, highlight: Color): Modifier =
    this.drawWithCache {
        val span = size.width * 2f
        val brush = Brush.linearGradient(
            colorStops = arrayOf(0f to base, 0.5f to highlight, 1f to base),
            start = Offset(0f, 0f),
            end = Offset(span, size.height),
        )
        onDrawBehind {
            val start = -span + clock.progress * (size.width + span)
            // The gradient moves with the canvas; the rectangle is put back
            // where it was, so only the band appears to travel.
            translate(left = start) { drawRect(brush, topLeft = Offset(-start, 0f), size = size) }
        }
    }

/** One placeholder rectangle at the card's own corner radius. */
@Composable
fun SkeletonBlock(
    modifier: Modifier = Modifier,
    corner: Dp = 6.dp,
) {
    val scheme = MaterialTheme.colorScheme
    val clock = LocalShimmer.current
    // On screen is what keeps the clock running; gone, it may stop.
    DisposableEffect(clock) {
        clock.join()
        onDispose { clock.leave() }
    }
    Box(
        modifier
            .clip(RoundedCornerShape(corner))
            .shimmer(
                clock,
                // Low contrast on purpose: a placeholder that pulses brightly
                // draws the eye to the part of the screen with no information.
                base = scheme.onSurface.copy(alpha = 0.08f),
                highlight = scheme.onSurface.copy(alpha = 0.16f),
            )
    )
}

/**
 * A card-shaped placeholder.
 *
 * Same scaffold as the real card, so the crossfade cannot shift the layout.
 * Hidden from screen readers: TalkBack reading out a dozen empty cards as
 * content is worse than silence, and the list announces "Loading" once.
 */
@Composable
fun SkeletonTile(modifier: Modifier = Modifier) {
    FileCardScaffold(
        modifier = modifier.clearAndSetSemantics { },
        preview = { SkeletonBlock(Modifier.fillMaxSize(), corner = 0.dp) },
        body = {
            SkeletonBlock(Modifier.fillMaxWidth(0.75f).height(14.dp))
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SkeletonBlock(Modifier.width(52.dp).height(11.dp))
                Spacer(Modifier.weight(1f))
                // Where the overflow button will be, so it does not pop in.
                SkeletonBlock(Modifier.size(18.dp), corner = 9.dp)
                Spacer(Modifier.width(10.dp))
            }
        },
    )
}

/** The list view's placeholder, matching [FileRow]'s height and rhythm. */
@Composable
fun SkeletonRow(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(ROW_HEIGHT)
            .padding(horizontal = 16.dp)
            .clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SkeletonBlock(Modifier.size(46.dp), corner = 12.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            SkeletonBlock(Modifier.fillMaxWidth(0.55f).height(14.dp))
            Spacer(Modifier.height(7.dp))
            SkeletonBlock(Modifier.width(70.dp).height(11.dp))
        }
    }
}

/* ---- the real card ------------------------------------------------------- */

/**
 * One file or folder in the grid.
 *
 * The press feedback is a scale rather than a colour change: at this size a
 * tint is hard to see under a thumbnail, and a card that gives slightly under
 * the finger reads as responsive.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileTile(
    api: CloudHubApi,
    entry: FileEntry,
    selected: Boolean,
    showFolder: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    favorite: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        if (pressed && !LocalReduceMotion.current) 0.96f else 1f,
        spring(dampingRatio = 0.62f, stiffness = 700f),
        label = "press",
    )

    FileCardScaffold(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .combinedClickable(
                interactionSource = interaction,
                indication = androidx.compose.material3.ripple(),
                onClick = onOpen,
                onLongClick = onLongPress,
                onClickLabel = if (entry.isDirectory) "Open folder" else "Open file",
            ),
        container = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surface,
        preview = {
            Preview(api, entry, Modifier.fillMaxSize())
            if (favorite) FavoriteBadge(Modifier.align(Alignment.TopEnd).padding(8.dp))
        },
        body = {
            Text(
                entry.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    subtitle(entry, showFolder),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onMenu, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.MoreVert, "Actions for ${entry.name}", Modifier.size(18.dp))
                }
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileRow(
    api: CloudHubApi,
    entry: FileEntry,
    selected: Boolean,
    showFolder: Boolean,
    onOpen: () -> Unit,
    onLongPress: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
    favorite: Boolean = false,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = ROW_HEIGHT)
            .padding(horizontal = 8.dp, vertical = 3.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
            )
            .combinedClickable(
                onClick = onOpen,
                onLongClick = onLongPress,
                onClickLabel = if (entry.isDirectory) "Open folder" else "Open file",
            )
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) { Preview(api, entry, Modifier.fillMaxSize()) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(entry.name, style = MaterialTheme.typography.bodyLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle(entry, showFolder), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (favorite) FavoriteBadge()
        IconButton(onClick = onMenu) { Icon(Icons.Default.MoreVert, "Actions for ${entry.name}") }
    }
}

/**
 * A starred file's mark.
 *
 * Gold on a dark disc, the way the play mark on a video sits over its frame:
 * a bare gold star vanishes against a bright photo, and against a white row in
 * the light theme it falls under the contrast a symbol needs to be seen.
 */
@Composable
fun FavoriteBadge(modifier: Modifier = Modifier) {
    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.5f), modifier = modifier.size(26.dp)) {
        Icon(Icons.Default.Star, "Favorite", tint = FAVORITE_GOLD, modifier = Modifier.padding(4.dp))
    }
}

/** The star's gold, shared by the badge, the sheet and the viewers. */
val FAVORITE_GOLD = Color(0xFFF2C14E)

/* ---- previews ------------------------------------------------------------ */

/**
 * A picture where there is one, an icon where there is not.
 *
 * An image's own loading state gets the same shimmer as the card skeleton --
 * the placeholder occupies the final size from the first frame, so the
 * thumbnail arriving changes nothing but colour.
 *
 * Folders have no preview: CloudHub's listing does not carry one, and fetching
 * each folder's contents to build a mosaic would be one extra request per card
 * on screen.
 */
@Composable
private fun Preview(api: CloudHubApi, entry: FileEntry, modifier: Modifier) {
    when (entry.kind) {
        FileEntry.Kind.FOLDER -> FolderGlyph(modifier)

        FileEntry.Kind.IMAGE -> ThumbnailImage(
            url = api.thumbnailUrl(entry).toString(),
            description = entry.name,
            modifier = modifier,
        )

        FileEntry.Kind.VIDEO -> Box(modifier, contentAlignment = Alignment.Center) {
            // The server's frame where it has one or makes them itself, and
            // one decoded here where it has none -- or where its own could not
            // be had, for a video its ffmpeg could not read.
            var decodeHere by remember(entry.path, entry.modified, entry.hasThumbnail) {
                mutableStateOf(!entry.hasThumbnail)
            }
            if (!decodeHere) {
                ThumbnailImage(
                    url = api.thumbnailUrl(entry).toString(),
                    description = entry.name,
                    modifier = Modifier.fillMaxSize(),
                    onError = { decodeHere = true },
                )
            } else {
                VideoFrameThumbnail(api, entry, Modifier.fillMaxSize())
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.45f),
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    Icons.Default.PlayArrow, null,
                    tint = Color.White,
                    modifier = Modifier.padding(6.dp),
                )
            }
        }

        else -> Icon(
            iconFor(entry), null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(30.dp),
        )
    }
}

/**
 * The server's thumbnail of a photo, never the photo: a 512 px WebP, decoded
 * at the size of the tile or row it fills. Through the thumbnail loader, whose
 * disk cache opening full-size photos cannot push it out of.
 *
 * AsyncImage, with the placeholder drawn underneath it, rather than
 * SubcomposeAsyncImage: a subcomposition per tile is the slow path Coil warns
 * against in a scrolling list, and every card on screen paid for one.
 */
@Composable
private fun ThumbnailImage(url: String, description: String, modifier: Modifier, onError: (() -> Unit)? = null) {
    val context = LocalContext.current
    val request = remember(url) { ImageRequest.Builder(context).data(url).crossfade(true).build() }
    var state by remember(url) { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
    Box(modifier, contentAlignment = Alignment.Center) {
        when (state) {
            AsyncImagePainter.State.Empty,
            is AsyncImagePainter.State.Loading -> SkeletonBlock(Modifier.fillMaxSize(), corner = 0.dp)
            is AsyncImagePainter.State.Error -> Icon(
                Icons.Default.InsertDriveFile, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
            is AsyncImagePainter.State.Success -> Unit
        }
        AsyncImage(
            model = request,
            contentDescription = description,
            imageLoader = CloudHubApp.thumbnailsOf(context),
            contentScale = ContentScale.Crop,
            onState = {
                state = it
                if (it is AsyncImagePainter.State.Error) onError?.invoke()
            },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * A video the server has no frame for, drawn by decoding one here.
 *
 * The tile used to be handed the video's own URL, which meant fetching the
 * whole video to draw a picture the size of a stamp -- over the connection
 * playback wants. Two things change that: only the first few megabytes are
 * asked for, and the frame that comes out is handed back to the server, so
 * this happens once for a file rather than once per device per folder view.
 *
 * A file whose index sits at the end of the container cannot be decoded from
 * a prefix. Those fall back to the old behaviour, but only while the file is
 * small enough for that to be a fair trade; a 4 GB film gets the icon.
 */
@Composable
private fun VideoFrameThumbnail(api: CloudHubApi, entry: FileEntry, modifier: Modifier) {
    val context = LocalContext.current
    var wholeFile by remember(entry.path) { mutableStateOf(false) }
    val range = if (wholeFile) null else VideoThumbnails.rangeHeader(entry.size)

    val key = VideoThumbnails.frameKey(entry.path, thumbnailVersion(entry.modified, entry.size))
    val request = remember(key, range) {
        ImageRequest.Builder(context)
            .data(api.streamUrl(entry.path).toString())
            .crossfade(true)
            .apply {
                if (range != null) {
                    setHeader("Range", range)
                    // A prefix must never be filed under the whole file's key:
                    // the next reader of that entry would get a truncated
                    // video and no way to know it.
                    diskCachePolicy(CachePolicy.DISABLED)
                    memoryCacheKey(key)
                }
            }
            .build()
    }

    var state by remember(request) { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
    Box(modifier, contentAlignment = Alignment.Center) {
        when (val current = state) {
            AsyncImagePainter.State.Empty,
            is AsyncImagePainter.State.Loading -> SkeletonBlock(Modifier.fillMaxSize(), corner = 0.dp)

            is AsyncImagePainter.State.Error -> {
                // Decoding from the prefix failed. Try the whole file once,
                // for a file where that is affordable.
                LaunchedEffect(entry.path, range) {
                    if (range != null && VideoThumbnails.mayFetchWholeFile(entry.size)) wholeFile = true
                }
                Icon(
                    Icons.Default.PlayArrow, null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp),
                )
            }

            is AsyncImagePainter.State.Success -> LaunchedEffect(key) {
                contributeFrame(api, entry, key, current)
            }
        }
        AsyncImage(
            model = request,
            contentDescription = entry.name,
            contentScale = ContentScale.Crop,
            onState = { state = it },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Hand the decoded frame to the server.
 *
 * Best effort on purpose: a thumbnail nobody could store is a thumbnail, not
 * an error, and the tile on screen is already drawn. The server keeps the
 * first one it is given, so a race between two devices costs one wasted POST.
 */
private suspend fun contributeFrame(api: CloudHubApi, entry: FileEntry, key: String, state: AsyncImagePainter.State.Success) {
    if (!VideoThumbnails.markContributed(key)) return
    runCatching {
        val encoded = withContext(Dispatchers.IO) {
            val frame = state.result.drawable.toBitmap()
            val (width, height) = VideoThumbnails.scaledSize(frame.width, frame.height)
            if (width <= 0 || height <= 0) return@withContext null
            val scaled = if (width == frame.width && height == frame.height) frame
            else android.graphics.Bitmap.createScaledBitmap(frame, width, height, true)

            val bytes = java.io.ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R)
                android.graphics.Bitmap.CompressFormat.WEBP_LOSSY
            else android.graphics.Bitmap.CompressFormat.WEBP
            if (!scaled.compress(format, VideoThumbnails.QUALITY, bytes)) return@withContext null
            android.util.Base64.encodeToString(bytes.toByteArray(), android.util.Base64.NO_WRAP)
        }
        if (encoded != null) api.contributeVideoThumbnail(entry.path, encoded)
    }
}

/**
 * A folder, tinted rather than grey.
 *
 * Folders make up most of a browsing screen, and a wall of identical grey
 * glyphs is what made the old grid look unfinished.
 */
@Composable
private fun FolderGlyph(modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier.background(
            Brush.linearGradient(
                listOf(
                    scheme.primary.copy(alpha = 0.16f),
                    scheme.secondary.copy(alpha = 0.10f),
                ),
            ),
        ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Default.Folder, null,
            tint = scheme.primary.copy(alpha = 0.85f),
            modifier = Modifier.fillMaxSize(0.42f),
        )
    }
}

fun iconFor(entry: FileEntry): ImageVector = when (entry.kind) {
    FileEntry.Kind.FOLDER -> Icons.Default.Folder
    FileEntry.Kind.AUDIO -> Icons.Default.MusicNote
    FileEntry.Kind.PDF -> Icons.Default.PictureAsPdf
    FileEntry.Kind.TEXT -> Icons.Default.Description
    else -> Icons.Default.InsertDriveFile
}

fun subtitle(entry: FileEntry, showFolder: Boolean): String {
    val head = if (entry.isDirectory) "Folder" else humanBytes(entry.size)
    // In search results the folder is the useful half; in a listing it is
    // already obvious from where you are.
    if (!showFolder) return head
    val parent = entry.path.substringBeforeLast('/', "").ifEmpty { "/" }
    return "$head · in $parent"
}

fun humanBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble() / 1024
    var index = 0
    while (value >= 1024 && index < units.lastIndex) { value /= 1024; index++ }
    return String.format(java.util.Locale.US, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[index])
}
