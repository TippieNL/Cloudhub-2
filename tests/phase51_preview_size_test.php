<?php
declare(strict_types=1);

/**
 * The size of the Android grid's previews.
 *
 * The sizes themselves are tested on the JVM, in PreviewSizeTest: which sizes
 * there are and in what order, the columns each makes on phones and tablets
 * (the same as GridCells.Adaptive), the pinch, which size draws the photo
 * rather than its thumbnail, and that the choice survives a restart. These
 * pin the wiring around them: every grid at the same size, three ways to
 * change it that all go through the model, and nothing else about the screen
 * moved by it.
 */
$root = dirname(__DIR__);
$kotlin = $root.'/android/app/src/main/java/nl/tippie/cloudhub';
$readKt = fn(string $path): string => (string)@file_get_contents($kotlin.'/'.$path);
$readTest = fn(string $name): string =>
    (string)@file_get_contents($root.'/android/app/src/test/java/nl/tippie/cloudhub/'.$name);

$sizes = $readKt('ui/PreviewSize.kt');
$controls = $readKt('ui/PreviewSizeControls.kt');
$files = $readKt('ui/FilesScreen.kt');
$favorites = $readKt('ui/FavoritesScreen.kt');
$cards = $readKt('ui/FileCards.kt');
$state = $readKt('ui/FilesViewModel.kt');
$settings = $readKt('ui/SettingsScreen.kt');
$stores = $readKt('data/Stores.kt');
$main = $readKt('MainActivity.kt');
$tests = $readTest('PreviewSizeTest.kt');

$checks = [];

/* --- the sizes ----------------------------------------------------------------- */

$checks['four sizes, smallest first'] =
    (bool)preg_match('/enum class PreviewSize\(val label: String, val minCellDp: Float\) \{\s+'
        .'EXTRA_SMALL\("Extra small", 72f\),\s+SMALL\("Small", 100f\),\s+MEDIUM\("Medium", 158f\),\s+LARGE\("Large", 300f\);/', $sizes);
// Medium is 158 dp, the one size every card was before there was a choice,
// so an install that never touches it sees the grid it always did.
$checks['Medium, the grid as it was, is the default'] =
    str_contains($sizes, 'val DEFAULT = MEDIUM')
    && str_contains($state, 'val preview: PreviewSize = PreviewSize.DEFAULT,')
    && !str_contains($files, 'GRID_MIN_CELL') && !str_contains($favorites, 'GRID_MIN_CELL');
$checks['a size the build does not know is read as the default'] =
    str_contains($sizes, 'entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: DEFAULT');

/* --- remembered ------------------------------------------------------------------ */

$checks['the size is kept with the sort and the view'] =
    str_contains($stores, 'prefs.getString("preview_size", null)')
    && str_contains($stores, 'prefs.edit().putString("preview_size", value).apply()')
    && str_contains($state, 'get() = PreviewSize.of(settings.previewSize)')
    && str_contains($state, 'set(value) { settings.previewSize = value.name }');
$checks['a launch opens at the size it was left at'] =
    str_contains($state, 'FilesState(sort = memory.sort, grid = memory.grid, preview = memory.preview)');
// Every control comes through the model, so none can change the size
// without it being saved -- and the grid, the menu and Settings agree.
$checks['every way of changing it goes through one place'] =
    str_contains($state, "fun setPreviewSize(size: PreviewSize) {\n        _state.update { it.copy(preview = size) }\n        memory.preview = size")
    && str_contains($state, 'fun resizePreviews(steps: Int): Boolean {')
    && str_contains($files, 'onPreviewSize = { model.setPreviewSize(it) },')
    && str_contains($files, 'onResize = model::resizePreviews,')
    && str_contains($favorites, '.pinchToResize(model::resizePreviews)')
    && str_contains($main, 'onPreview = { model.setPreviewSize(it) },');

/* --- every grid at the one size ---------------------------------------------------- */

$checks['the folder grid and its skeleton are drawn at the size'] =
    substr_count($files, 'GridCells.Adaptive(minSize = preview.minCell)') === 2
    && str_contains($files, 'SkeletonList(grid = state.grid, preview = state.preview)')
    && str_contains($files, 'SkeletonTile(compact = preview.compact)')
    && str_contains($files, 'cardHeightDp(PreviewGrid.cellWidthDp(maxWidth.value, preview).toInt(), preview.compact)')
    && str_contains($files, 'compact = preview.compact,')
    && str_contains($files, 'sharp = sharp,');
$checks['so is the Favorites grid'] =
    str_contains($favorites, 'GridCells.Adaptive(minSize = state.preview.minCell)')
    && str_contains($favorites, 'compact = state.preview.compact,')
    && str_contains($favorites, 'val sharp = rememberSharpPreviews(state.preview)');
// A compact card and its placeholder share the scaffold, as the others do.
$checks['an Extra small card and its placeholder are the same shape'] =
    str_contains($cards, 'val CARD_TEXT_HEIGHT_COMPACT = 36.dp')
    && str_contains($cards, '.heightIn(min = if (compact) CARD_TEXT_HEIGHT_COMPACT else CARD_TEXT_HEIGHT)')
    && str_contains($cards, 'fun SkeletonTile(modifier: Modifier = Modifier, compact: Boolean = false) {')
    && substr_count($cards, 'compact = compact,') === 2;
// The list has one size of row.
$fileRow = (string)substr($cards, (int)strpos($cards, 'fun FileRow('), 1500);
$checks['the list is left as it was'] =
    !str_contains($fileRow, 'compact') && !str_contains($fileRow, 'sharp');

// The size is not part of what a scroll state belongs to: a pinch keeps the
// grid, and the file at the top of the screen, rather than starting the
// folder again from the top.
$checks['changing the size keeps your place'] =
    str_contains($files, 'private data class Arrival(val path: String, val grid: Boolean, val searching: Boolean)');

/* --- the three controls ----------------------------------------------------------- */

// Before the grid and its cards see the touch, and only with two fingers:
// one finger scrolls, taps and long-presses as it always did.
$checks['a pinch is two fingers, taken before the grid scrolls'] =
    str_contains($controls, 'awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)')
    && str_contains($controls, 'awaitPointerEvent(PointerEventPass.Initial)')
    && str_contains($controls, 'if (event.changes.count { it.pressed } >= 2) {')
    && str_contains($controls, 'event.changes.forEach { it.consume() }')
    && str_contains($files, 'modifier = Modifier.fillMaxSize().pinchToResize(onResize),');
$checks['a pinch walks one size at a time'] =
    str_contains($controls, 'val step = PreviewGrid.pinchStep(zoom)')
    && (bool)preg_match('/if \(step != 0\) \{.*?zoom = 1f/s', $controls);
$checks['a step that changed the size can be felt'] =
    str_contains($controls, 'if (latest(step)) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)');

// The menu stays open, so the grid can be watched changing behind it, and is
// offered in the grid only.
$menu = (string)substr($files, (int)strpos($files, 'MenuHeading("Preview size")'), 400);
$checks['the menu offers the size in the grid, and stays open'] =
    (bool)preg_match('/if \(grid\) \{\s+MenuHeading\("Preview size"\)\s+PreviewSizeStepper\(\s+size = preview,\s+onChange = onPreviewSize,/', $files)
    && !str_contains($menu, 'onOverflow(false)');
$checks['so does Settings, with the same control'] =
    str_contains($settings, 'title = "Preview size",')
    && str_contains($settings, 'trailing = { PreviewSizeStepper(size = preview, onChange = onPreview) },');
$checks['the ends of the range are disabled, and the new size is read out'] =
    str_contains($controls, 'enabled = !size.isSmallest')
    && str_contains($controls, 'enabled = !size.isLargest')
    && str_contains($controls, 'liveRegion = LiveRegionMode.Polite');

/* --- what a Large card draws -------------------------------------------------------- */

// Phase 50 keeps photos out of the grid. Large is the one exception, and only
// where the thumbnail would be stretched: one card across a phone.
$checks['only Large draws the photo, over its thumbnail'] =
    str_contains($sizes, 'size == PreviewSize.LARGE && cardWidthPx > ORIGINAL_ABOVE_PX')
    && str_contains($sizes, 'const val ORIGINAL_ABOVE_PX = PhotoThumbnails.MAX_EDGE_PX * 5 / 4')
    && (bool)preg_match('/ThumbnailImage\(\s+url = url,.*?\)\s+if \(sharp\) SharpPhoto\(api, entry, Modifier\.fillMaxSize\(\)\)/s', $cards);
// The viewer's own request, so opening the photo afterwards reads it from the
// cache; decoded as a still, at the card's size.
$sharp = (string)substr($cards, (int)strpos($cards, 'private fun SharpPhoto('), 900);
$checks['through the viewer\'s cache, as a still'] =
    str_contains($sharp, 'api.previewUrl(entry.path, entry.modified)')
    && str_contains($sharp, '.decoderFactory(BitmapFactoryDecoder.Factory())')
    && !str_contains($sharp, 'imageLoader =');

/* --- tested ---------------------------------------------------------------------------- */

$checks['the sizes are tested without a server'] =
    str_contains($tests, 'class PreviewSizeTest')
    && str_contains($tests, 'on every ordinary phone the four sizes are four, three, two and one column')
    && str_contains($tests, 'the columns are the ones GridCells Adaptive makes')
    && str_contains($tests, 'Medium downloads what it always did, even on the densest phone')
    && str_contains($tests, 'a size chosen is the size the next launch opens with')
    && !str_contains($tests, 'CLOUDHUB_TEST_URL');

$bad = false;
foreach ($checks as $name => $ok) {
    echo ($ok ? '[PASS] ' : '[FAIL] ').$name.PHP_EOL;
    $bad = $bad || !$ok;
}
exit($bad ? 1 : 0);
