package nl.tippie.cloudhub.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The narrowest a card at this size may be, for GridCells.Adaptive. */
val PreviewSize.minCell: Dp get() = minCellDp.dp

/**
 * Pinch the grid to change the size of its cards: fingers apart for larger,
 * together for smaller -- the gesture a phone's own gallery uses.
 *
 * Read on the Initial pass, before the grid and its cards see the touch, and
 * only while two or more fingers are down: one finger still scrolls, taps and
 * long-presses exactly as before. Once a second finger lands the touch is the
 * pinch's, so the grid does not scroll under it and the card under the first
 * finger does not open, or get selected, when the fingers lift.
 *
 * [onStep] is given +1 or -1 and answers whether the size changed; a step
 * that did gives a light tick, so the size can be felt changing as well as
 * seen. One at the end of the range gives nothing.
 */
@Composable
fun Modifier.pinchToResize(onStep: (Int) -> Boolean): Modifier {
    val latest by rememberUpdatedState(onStep)
    val haptics = LocalHapticFeedback.current
    return this.pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var zoom = 1f
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.count { it.pressed } >= 2) {
                    zoom *= event.calculateZoom()
                    event.changes.forEach { it.consume() }
                    val step = PreviewGrid.pinchStep(zoom)
                    if (step != 0) {
                        // Counted again from here, so the next size needs a
                        // pinch of its own rather than following at once.
                        zoom = 1f
                        if (latest(step)) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
            } while (event.changes.any { it.pressed })
        }
    }
}

/**
 * Smaller, the size by name, larger.
 *
 * The same control in the overflow menu and in Settings, so the two cannot
 * come to disagree about what the sizes are called or which way is which. The
 * buttons at either end of the range are disabled rather than hidden, so the
 * control keeps its shape and says there is no further to go. The name is a
 * polite live region: TalkBack reads the new size when a button changes it.
 */
@Composable
fun PreviewSizeStepper(
    size: PreviewSize,
    onChange: (PreviewSize) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        IconButton(onClick = { onChange(size.smaller()) }, enabled = !size.isSmallest) {
            Icon(Icons.Default.ZoomOut, "Smaller previews")
        }
        Text(
            size.label,
            style = MaterialTheme.typography.labelLarge,
            textAlign = TextAlign.Center,
            maxLines = 1,
            // Wide enough for the longest name, so the buttons do not move
            // as the name under the finger changes length.
            modifier = Modifier
                .widthIn(min = 88.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        IconButton(onClick = { onChange(size.larger()) }, enabled = !size.isLargest) {
            Icon(Icons.Default.ZoomIn, "Larger previews")
        }
    }
}
