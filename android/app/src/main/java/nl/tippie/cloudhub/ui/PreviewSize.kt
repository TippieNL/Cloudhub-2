package nl.tippie.cloudhub.ui

import kotlin.math.floor

/**
 * How big the grid draws its cards.
 *
 * Each size is the narrowest a card may be, and the grid fits as many as the
 * screen has room for, as it always has -- so a size means the same physical
 * card on a small phone and a tablet, and a tablet simply gets more of them.
 * On an ordinary phone (360-430 dp) the four sizes are four, three, two and
 * one column, never two sizes with the same count.
 *
 * Medium is the grid as it was before there was a choice, and stays the
 * default. Stored by the enum's own name, like the sort, so the preferences
 * file stays readable and reordering the sizes cannot change a saved one.
 */
enum class PreviewSize(val label: String, val minCellDp: Float) {
    EXTRA_SMALL("Extra small", 72f),
    SMALL("Small", 100f),
    MEDIUM("Medium", 158f),
    LARGE("Large", 300f);

    /**
     * A card too narrow for the name over two lines and the size beside the
     * menu: it shows the name on one line beside the menu, and no size.
     */
    val compact: Boolean get() = this == EXTRA_SMALL

    val isSmallest: Boolean get() = ordinal == 0
    val isLargest: Boolean get() = ordinal == entries.lastIndex

    /** One size up, or this one when there is none. */
    fun larger(): PreviewSize = entries.getOrElse(ordinal + 1) { this }

    /** One size down, or this one when there is none. */
    fun smaller(): PreviewSize = entries.getOrElse(ordinal - 1) { this }

    /** [steps] sizes up (positive) or down (negative), stopping at either end. */
    fun stepped(steps: Int): PreviewSize = entries[(ordinal + steps).coerceIn(0, entries.lastIndex)]

    companion object {
        val DEFAULT = MEDIUM

        /** A saved name back to its size; anything unrecognised is the default. */
        fun of(name: String?): PreviewSize =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: DEFAULT
    }
}

/**
 * The arithmetic behind the grid, kept apart from Compose so it can be tested
 * on the host.
 */
object PreviewGrid {

    /** The grid's padding and the gap between its cards, in dp. */
    const val PADDING_DP = 14f
    const val GAP_DP = 12f

    /**
     * How many columns a grid [widthDp] wide makes of cards at least [size]
     * wide: what GridCells.Adaptive does, so the skeleton and the choice of
     * picture below agree with the grid actually drawn.
     */
    fun columns(widthDp: Float, size: PreviewSize): Int {
        val available = widthDp - 2 * PADDING_DP
        return floor((available + GAP_DP) / (size.minCellDp + GAP_DP)).toInt().coerceAtLeast(1)
    }

    /** How wide each card then is, in dp. */
    fun cellWidthDp(widthDp: Float, size: PreviewSize): Float {
        val count = columns(widthDp, size)
        val available = widthDp - 2 * PADDING_DP
        return ((available - GAP_DP * (count - 1)) / count).coerceAtLeast(0f)
    }

    /* ---- pinching ------------------------------------------------------- */

    /** Fingers spread this far apart since the last step: one size larger. */
    const val PINCH_OUT = 1.25f

    /** Fingers drawn this far together: one size smaller. */
    const val PINCH_IN = 0.8f

    /**
     * What a pinch of [zoom] -- the distance between the fingers now over the
     * distance at the last step -- asks for: +1 a size larger, -1 smaller, 0
     * not yet. One step at a time, and the distance counted again from each
     * step, so a long pinch walks through the sizes rather than jumping to
     * the end, and a slight wobble between fingers changes nothing.
     */
    fun pinchStep(zoom: Float): Int = when {
        zoom >= PINCH_OUT -> 1
        zoom <= PINCH_IN -> -1
        else -> 0
    }

    /* ---- what to draw in a photo's card ---------------------------------- */

    /**
     * Above this many pixels across, the server's thumbnail -- 512 px on its
     * longest side -- would be stretched by more than a quarter to fill the
     * card, and shows it.
     */
    const val ORIGINAL_ABOVE_PX = PhotoThumbnails.MAX_EDGE_PX * 5 / 4

    /**
     * Whether a photo's card draws the photo itself rather than the server's
     * thumbnail.
     *
     * Large only: one card across a phone is twice the thumbnail's width, and
     * a thumbnail stretched that far is plainly soft. The photo is the one the
     * viewer opens, through the same cache, so opening it afterwards costs
     * nothing. Every other size draws the thumbnail exactly as before -- even
     * on a phone dense enough for a Medium card to be a little wider than it --
     * so choosing nothing changes nothing about what the app downloads.
     */
    fun wantsOriginal(size: PreviewSize, cardWidthPx: Int): Boolean =
        size == PreviewSize.LARGE && cardWidthPx > ORIGINAL_ABOVE_PX
}
