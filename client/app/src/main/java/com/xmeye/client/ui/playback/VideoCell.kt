package com.xmeye.client.ui.playback

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.PlaybackStream

/**
 * A rectangle in root-view pixels — the only Compose geometry the viewport plan needs. Plain floats
 * rather than a ui-geometry type, so the plan in [PlaybackViewModel] stays JVM-testable.
 */
data class Bounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {

    /**
     * Whether the rectangle holds anything: a zero edge means a cell that was laid out with no
     * rectangle to show — nothing to render into, and nothing a user could see either.
     */
    val isEmpty: Boolean get() = right <= left || bottom <= top

    /**
     * Overlap in both axes, and only between rectangles that have area. Touching edges are not an
     * overlap, so a cell scrolled exactly out of the viewport is out, not hanging on by a hair —
     * and an empty one is out however it sits inside the other.
     */
    fun intersects(other: Bounds): Boolean =
        !isEmpty && !other.isEmpty &&
            left < other.right && other.left < right && top < other.bottom && other.top < bottom
}

/** [coordinates]' own rectangle, in the root view's pixels — the space the grid and its cells share. */
fun LayoutCoordinates.toBounds(): Bounds = boundsInRoot().let {
    Bounds(left = it.left, top = it.top, right = it.right, bottom = it.bottom)
}

/**
 * One camera in the grid: a raw [SurfaceView] the engine renders into, the camera's name, the
 * stream's quality badge, and the placeholder a cell admitted before its surface exists draws.
 *
 * The cell invents its own identity and hands it back with every callback — the pattern the
 * fullscreen screen uses, one identity per grid cell. A scroll retires a cell and composes its
 * successor in an order nobody controls; the identity is what keeps the retired one's
 * `surfaceDestroyed` and its disposal from speaking for the cell that replaced it. Keyed on the
 * channel, so the identity is as stable as the grid item it belongs to.
 *
 * Tapping a cell asks for fullscreen; whether and how that happens is the ViewModel's decision.
 * Not unit-tested (Compose); the state it drives is [PlaybackViewModel]'s, and that is.
 */
@Composable
fun VideoCell(
    viewModel: PlaybackViewModel,
    channel: Channel,
    stream: PlaybackStream,
    waiting: Boolean,
    modifier: Modifier = Modifier,
) {
    val cell = remember(channel.id) { Any() }
    DisposableEffect(cell) {
        onDispose { viewModel.onGridCellDisposed(cell) }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { viewModel.onCellPositioned(cell, channel.id, it.toBounds()) }
            .background(color = MaterialTheme.colorScheme.surfaceVariant)
            .clickable { viewModel.enterFullscreen(channel.id) },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(
                        object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                viewModel.onGridSurfaceAvailable(cell, channel.id, holder.surface)
                            }

                            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                                // The engine re-renders into the same surface; nothing to re-open for.
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                viewModel.onGridSurfaceDestroyed(cell)
                            }
                        },
                    )
                }
            },
        )

        CellLabel(channel = channel, modifier = Modifier.align(Alignment.TopStart).padding(4.dp))
        QualityBadge(stream = stream, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp))
        if (waiting) {
            // The policy admitted this cell and there is nothing to render into yet: say so where
            // the picture would be, rather than leaving a black rectangle that looks like a fault.
            Text(
                text = "waiting for surface",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

/** Which camera this is — the number the device knows it by, and the name the user gave it. */
@Composable
private fun CellLabel(channel: Channel, modifier: Modifier = Modifier) {
    Tag(modifier = modifier) {
        Text(
            text = "ch${channel.id} ${channel.name}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * The stream a cell is on: SD is the sub-stream the grid plays, HD the main stream a fullscreen
 * upgrade costs. The grid plays SUB, so its badges read SD — the badge is the cell's own truth, not
 * the screen's.
 */
@Composable
private fun QualityBadge(stream: PlaybackStream, modifier: Modifier = Modifier) {
    Tag(modifier = modifier) {
        Text(
            text = if (stream == PlaybackStream.MAIN) "HD" else "SD",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The little plate cell overlays sit on, so they read over whatever the camera is showing. */
@Composable
private fun Tag(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = TAG_ALPHA),
        content = { Box(modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) { content() } },
    )
}

/** How see-through a cell's label and badge are: readable, and not the point of the picture. */
private const val TAG_ALPHA = 0.6f
