package nl.tippie.cloudhub

import nl.tippie.cloudhub.net.CloudHubApi
import nl.tippie.cloudhub.net.CloudHubClient
import nl.tippie.cloudhub.net.InMemoryCookieStore
import nl.tippie.cloudhub.net.PinnedCertificates
import nl.tippie.cloudhub.ui.CARD_TEXT_HEIGHT
import nl.tippie.cloudhub.ui.CARD_TEXT_HEIGHT_COMPACT
import nl.tippie.cloudhub.ui.FilesViewModel
import nl.tippie.cloudhub.ui.InMemoryViewMemory
import nl.tippie.cloudhub.ui.PhotoThumbnails
import nl.tippie.cloudhub.ui.PreviewGrid
import nl.tippie.cloudhub.ui.PreviewSize
import nl.tippie.cloudhub.ui.PreviewSize.EXTRA_SMALL
import nl.tippie.cloudhub.ui.PreviewSize.LARGE
import nl.tippie.cloudhub.ui.PreviewSize.MEDIUM
import nl.tippie.cloudhub.ui.PreviewSize.SMALL
import nl.tippie.cloudhub.ui.ViewMemory
import nl.tippie.cloudhub.ui.cardHeightDp
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The size of the grid's cards: which sizes there are, the columns each makes,
 * the pinch, the choice of picture, and that the choice survives a restart.
 */
class PreviewSizeTest {

    /* ---- the sizes ------------------------------------------------------ */

    @Test fun `the sizes run smallest to largest, with Medium the default`() {
        assertEquals(listOf(EXTRA_SMALL, SMALL, MEDIUM, LARGE), PreviewSize.entries.toList())
        assertEquals(MEDIUM, PreviewSize.DEFAULT)
        val widths = PreviewSize.entries.map { it.minCellDp }
        assertEquals(widths.sorted(), widths)
        assertEquals(widths.size, widths.toSet().size)
    }

    @Test fun `Medium is the grid as it was before there was a choice`() {
        assertEquals(158f, MEDIUM.minCellDp)
    }

    @Test fun `larger and smaller stop at either end`() {
        assertEquals(SMALL, EXTRA_SMALL.larger())
        assertEquals(LARGE, MEDIUM.larger())
        assertEquals(LARGE, LARGE.larger())
        assertEquals(SMALL, MEDIUM.smaller())
        assertEquals(EXTRA_SMALL, EXTRA_SMALL.smaller())
        assertTrue(EXTRA_SMALL.isSmallest && !EXTRA_SMALL.isLargest)
        assertTrue(LARGE.isLargest && !LARGE.isSmallest)
        assertFalse(MEDIUM.isSmallest || MEDIUM.isLargest)
    }

    @Test fun `stepping several sizes at once is clamped too`() {
        assertEquals(LARGE, EXTRA_SMALL.stepped(10))
        assertEquals(EXTRA_SMALL, LARGE.stepped(-10))
        assertEquals(MEDIUM, MEDIUM.stepped(0))
        assertEquals(SMALL, LARGE.stepped(-2))
    }

    @Test fun `only Extra small is compact`() {
        assertEquals(listOf(EXTRA_SMALL), PreviewSize.entries.filter { it.compact })
    }

    @Test fun `a saved name is read back as its size, and anything else as the default`() {
        for (size in PreviewSize.entries) assertEquals(size, PreviewSize.of(size.name))
        assertEquals(MEDIUM, PreviewSize.of(null))
        assertEquals(MEDIUM, PreviewSize.of(""))
        // Saved by a build with a size this one does not have.
        assertEquals(MEDIUM, PreviewSize.of("ENORMOUS"))
        assertEquals(LARGE, PreviewSize.of("large"))
    }

    /* ---- columns -------------------------------------------------------- */

    @Test fun `on every ordinary phone the four sizes are four, three, two and one column`() {
        // From a small Android phone to a large one, in portrait.
        for (width in listOf(360f, 384f, 393f, 411f, 412f, 430f)) {
            assertEquals(
                listOf(4, 3, 2, 1),
                PreviewSize.entries.map { PreviewGrid.columns(width, it) },
                "at $width dp",
            )
        }
    }

    @Test fun `a tablet gets more columns at every size, and fewer as the size grows`() {
        for (width in listOf(600f, 800f, 1280f)) {
            val columns = PreviewSize.entries.map { PreviewGrid.columns(width, it) }
            assertEquals(columns.sortedDescending(), columns, "at $width dp")
            assertEquals(columns.size, columns.toSet().size, "every size differs at $width dp")
            for (size in PreviewSize.entries) {
                assertTrue(PreviewGrid.columns(width, size) >= PreviewGrid.columns(411f, size))
            }
        }
    }

    @Test fun `the columns are the ones GridCells Adaptive makes`() {
        // Compose: max((available + spacing) / (minSize + spacing), 1), with
        // the content padding already taken off the available width.
        for (width in 200..1400 step 7) {
            for (size in PreviewSize.entries) {
                val available = width - 2 * PreviewGrid.PADDING_DP
                val expected = maxOf(((available + PreviewGrid.GAP_DP) / (size.minCellDp + PreviewGrid.GAP_DP)).toInt(), 1)
                assertEquals(expected, PreviewGrid.columns(width.toFloat(), size), "$size at $width dp")
            }
        }
    }

    @Test fun `the cards and the gaps between them fill the row exactly`() {
        for (width in listOf(360f, 411f, 800f)) {
            for (size in PreviewSize.entries) {
                val n = PreviewGrid.columns(width, size)
                val cell = PreviewGrid.cellWidthDp(width, size)
                val used = n * cell + (n - 1) * PreviewGrid.GAP_DP + 2 * PreviewGrid.PADDING_DP
                assertTrue(abs(used - width) < 0.01f, "$size at $width dp uses $used")
                // Never narrower than the size allows, but on a screen narrower
                // than one card, where the single column takes what there is.
                assertTrue(cell >= size.minCellDp || n == 1, "$size at $width dp is $cell wide")
            }
        }
    }

    @Test fun `a window too narrow for any card still gets one column`() {
        for (size in PreviewSize.entries) {
            assertEquals(1, PreviewGrid.columns(0f, size))
            assertTrue(PreviewGrid.cellWidthDp(0f, size) >= 0f)
        }
    }

    @Test fun `a compact card is shorter, so the skeleton fills the screen with as many`() {
        assertTrue(CARD_TEXT_HEIGHT_COMPACT < CARD_TEXT_HEIGHT)
        assertTrue(cardHeightDp(90, compact = true) < cardHeightDp(90))
        // The default is the card as it was.
        assertEquals(cardHeightDp(160, compact = false), cardHeightDp(160))
    }

    /* ---- pinching ------------------------------------------------------- */

    @Test fun `fingers apart is one size larger, together one smaller`() {
        assertEquals(1, PreviewGrid.pinchStep(PreviewGrid.PINCH_OUT))
        assertEquals(1, PreviewGrid.pinchStep(2f))
        assertEquals(-1, PreviewGrid.pinchStep(PreviewGrid.PINCH_IN))
        assertEquals(-1, PreviewGrid.pinchStep(0.4f))
    }

    @Test fun `a small wobble between the fingers changes nothing`() {
        for (zoom in listOf(0.81f, 0.9f, 1f, 1.1f, 1.24f)) assertEquals(0, PreviewGrid.pinchStep(zoom), "at $zoom")
    }

    @Test fun `a step takes as much pinching either way`() {
        // Out by a quarter and in by a fifth are the same distance on the
        // scale the fingers move on: 1.25 x 0.8 = 1.
        assertEquals(1f, PreviewGrid.PINCH_OUT * PreviewGrid.PINCH_IN, 1e-6f)
    }

    /* ---- which picture -------------------------------------------------- */

    @Test fun `only Large draws the photo, and only where the thumbnail would stretch`() {
        val wide = 1_100 // one card across a phone at about 2.75x
        assertTrue(PreviewGrid.wantsOriginal(LARGE, wide))
        for (size in listOf(EXTRA_SMALL, SMALL, MEDIUM)) assertFalse(PreviewGrid.wantsOriginal(size, wide), "$size")
        // A Large card the thumbnail still fills -- a tablet's narrower column.
        assertFalse(PreviewGrid.wantsOriginal(LARGE, PhotoThumbnails.MAX_EDGE_PX))
        assertFalse(PreviewGrid.wantsOriginal(LARGE, PreviewGrid.ORIGINAL_ABOVE_PX))
        assertTrue(PreviewGrid.wantsOriginal(LARGE, PreviewGrid.ORIGINAL_ABOVE_PX + 1))
    }

    @Test fun `Medium downloads what it always did, even on the densest phone`() {
        // 411 dp at 3.5x: a Medium card is a little wider than the thumbnail,
        // which stays what it draws -- choosing nothing must change nothing.
        val px = (PreviewGrid.cellWidthDp(411f, MEDIUM) * 3.5f).toInt()
        assertTrue(px > PreviewGrid.ORIGINAL_ABOVE_PX)
        assertFalse(PreviewGrid.wantsOriginal(MEDIUM, px))
    }

    @Test fun `Large on a phone is wide enough to want the photo at any ordinary density`() {
        for (density in listOf(2f, 2.625f, 3f, 3.5f)) {
            val px = (PreviewGrid.cellWidthDp(360f, LARGE) * density).toInt()
            assertTrue(PreviewGrid.wantsOriginal(LARGE, px), "at ${density}x")
        }
    }

    /* ---- remembered ----------------------------------------------------- */

    private fun model(memory: ViewMemory) = FilesViewModel(
        CloudHubApi("http://127.0.0.1:9", CloudHubClient(InMemoryCookieStore(), object : PinnedCertificates {
            override fun isPinned(fingerprint: String) = false
        })),
        memory,
    )

    @Test fun `a first launch opens at Medium`() {
        assertEquals(MEDIUM, model(InMemoryViewMemory()).state.value.preview)
    }

    @Test fun `a size chosen is the size the next launch opens with`() {
        val saved = InMemoryViewMemory()
        model(saved).setPreviewSize(SMALL)
        assertEquals(SMALL, saved.preview)
        assertEquals(SMALL, model(saved).state.value.preview)
    }

    @Test fun `a pinch steps the size and is remembered the same way`() {
        val saved = InMemoryViewMemory()
        val files = model(saved)
        assertTrue(files.resizePreviews(1))
        assertEquals(LARGE, files.state.value.preview)
        assertEquals(LARGE, model(saved).state.value.preview)
        assertTrue(files.resizePreviews(-1))
        assertTrue(files.resizePreviews(-1))
        assertEquals(SMALL, files.state.value.preview)
        assertEquals(SMALL, saved.preview)
    }

    @Test fun `a pinch past either end changes nothing, and says so`() {
        val saved = InMemoryViewMemory(preview = LARGE)
        val files = model(saved)
        assertFalse(files.resizePreviews(1))
        assertEquals(LARGE, files.state.value.preview)

        files.setPreviewSize(EXTRA_SMALL)
        assertFalse(files.resizePreviews(-1))
        assertEquals(EXTRA_SMALL, files.state.value.preview)
    }

    @Test fun `the size leaves the sort and the view alone`() {
        val saved = InMemoryViewMemory(grid = false)
        val files = model(saved)
        val before = files.state.value
        files.setPreviewSize(EXTRA_SMALL)
        val after = files.state.value
        assertEquals(before.sort, after.sort)
        assertEquals(false, after.grid)
        assertEquals(false, saved.grid)
    }
}
