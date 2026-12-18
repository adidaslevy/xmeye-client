package com.xmeye.client.ui.playback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import com.xmeye.client.transport.PlaybackStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * The grid page: every camera the device reported, playing one shared clock on sub-streams, two to a
 * row, scrollable — the screen the spec's main view is once there is more than one camera.
 *
 * The page is the viewport policy's *reporter*, not its decider. It hands [PlaybackViewModel] the
 * grid's bounds and each cell's ([VideoCell]), and [com.xmeye.client.domain.GridCoordinator.setVisible]
 * decides who plays: visible cells on SUB, off-screen ones stopped after their grace period, a
 * viewport worth more than the concurrency cap degraded from the bottom of the screen. Tapping a
 * cell is the fullscreen upgrade — MAIN, at the shared clock — and the detail screen
 * ([PlaybackScreen]) that follows is this same ViewModel, so the clocks and the seek state survive
 * the swap in both directions.
 *
 * Not unit-tested (Compose); everything it says to the device goes through [PlaybackViewModel],
 * and that is.
 */
@Composable
fun GridPage(viewModel: PlaybackViewModel) {
    // Leaving the grid must leave the device too — on the way into the detail the detail's own open
    // does the stopping, and on a rotation (where the page's surfaces die under still-live players)
    // this teardown is what makes the next page open afresh instead of into dead surfaces.
    DisposableEffect(Unit) {
        onDispose { viewModel.gridPageDisposed() }
    }

    val failure by viewModel.failure.collectAsState()
    val paused by viewModel.paused.collectAsState()
    val day by viewModel.day.collectAsState()
    val cursor by viewModel.timeline.cursor.collectAsState()
    val devicePosition by viewModel.timeline.devicePosition.collectAsState()
    val waiting by viewModel.waitingForSurface.collectAsState()

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Text(text = "Grid · $day", style = MaterialTheme.typography.titleMedium)
        failure?.let {
            Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        GridControls(
            viewModel = viewModel,
            paused = paused,
            cursor = cursor,
            devicePosition = devicePosition,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        LazyVerticalGrid(
            columns = GridCells.Fixed(GRID_COLUMNS),
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 8.dp)
                // The rectangle "visible" is measured in. Cells report their own bounds in the same
                // root coordinates, so an intersection here is a cell the user can actually see.
                .onGloballyPositioned { viewModel.onViewportBounds(it.toBounds()) },
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(viewModel.channels, key = { it.id }) { channel ->
                VideoCell(
                    viewModel = viewModel,
                    channel = channel,
                    stream = PlaybackStream.SUB, // the grid plays the cheap stream; MAIN is the fullscreen upgrade
                    waiting = channel.id in waiting,
                    modifier = Modifier.aspectRatio(CELL_ASPECT),
                )
            }
        }
    }
}

/** Everything the grid does to the whole grid at once: pause it, and move its clock. */
@Composable
private fun GridControls(
    viewModel: PlaybackViewModel,
    paused: Boolean,
    cursor: LocalDateTime,
    devicePosition: LocalDateTime?,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = viewModel::togglePause) { Text(if (paused) "Play" else "Pause") }
        OutlinedButton(onClick = { viewModel.seekBy(-SEEK_STEP_SECONDS) }) { Text("−${SEEK_STEP_SECONDS}s") }
        OutlinedButton(onClick = { viewModel.seekBy(SEEK_STEP_SECONDS) }) { Text("+${SEEK_STEP_SECONDS}s") }
        Spacer(Modifier.weight(1f))
        Text(
            text = CLOCK.format(cursor) + (devicePosition?.let { " · device ${CLOCK.format(it)}" } ?: ""),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 12.dp),
        )
    }
}

/** Two columns of cells: 2×2 for up to four cameras, 2×4 for eight. */
private const val GRID_COLUMNS = 2

/** A camera's picture shape, so a cell reserves its height before its surface has anything to show. */
private const val CELL_ASPECT = 16f / 9f

/** What the grid's seek buttons step by: seconds, as the spec asks, not whole minutes. */
private const val SEEK_STEP_SECONDS = 10L

private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
