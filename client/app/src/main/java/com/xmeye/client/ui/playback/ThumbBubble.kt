package com.xmeye.client.ui.playback

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * What the scrub bubble is showing: the position it is pinned to, and that position's thumbnail once
 * the device answers. `image` is null while the fetch is running — and stays null forever on
 * firmware without brief images (the spike's question, see [ThumbCache]) — so the time text is the
 * bubble's floor, not its loading state.
 */
data class ThumbPreview(val at: LocalDateTime, val image: ImageBitmap?)

/** The time the bubble shows even when the picture never arrives. */
private val PREVIEW_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/**
 * The scrub bubble: a small card floating over the timeline's top edge, pinned to the playhead,
 * showing the frame the device has recorded where the finger is — or, until that arrives, the time.
 * Not unit-tested (Compose); the state that drives it is [PlaybackViewModel]'s and that is.
 *
 * [cursorXPx] is where the timeline drew the cursor, in the timeline's own pixels: the bubble tracks
 * the playhead, clamped inside the widget so it can never run off the edge of the screen.
 */
@Composable
fun ThumbBubble(preview: ThumbPreview, cursorXPx: Float, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.floatsAbove(cursorXPx),
        shape = RoundedCornerShape(8.dp),
        tonalElevation = 4.dp,
        shadowElevation = 4.dp,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(4.dp),
        ) {
            preview.image?.let { image ->
                Image(
                    bitmap = image,
                    contentDescription = "Recorded frame at ${PREVIEW_TIME.format(preview.at)}",
                    modifier = Modifier.width(96.dp).height(54.dp),
                )
            }
            Text(
                text = PREVIEW_TIME.format(preview.at),
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/**
 * Anchors the bubble over [x]: its own width centred on [x] and clamped into the parent, so a cursor
 * at either end of the day leaves the bubble visible rather than half off the widget. Measured with
 * its own height, which is what makes it float over the timeline instead of pushing content down.
 */
private fun Modifier.floatsAbove(x: Float): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    val width = constraints.maxWidth.coerceAtLeast(0)
    val centre = x.roundToInt().coerceIn(0, width)
    val left = (centre - placeable.width / 2).coerceIn(0, (width - placeable.width).coerceAtLeast(0))
    layout(width, placeable.height) {
        placeable.placeRelative(left, 0)
    }
}
