package com.xmeye.client.ui.playback

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.xmeye.client.domain.model.RecordType
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.ui.playback.timeline.TimelineScale
import com.xmeye.client.ui.playback.timeline.TimelineState
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The playback screen: the device's own picture, the month's recording days, the day's recording map,
 * and the two clocks.
 *
 * The video cell is a raw [SurfaceView] — the vendor engine renders straight into its surface —
 * whose lifecycle callbacks are the only thing that tells [PlaybackViewModel] there is something to
 * play into. Above the timeline sits the [CalendarStrip] — the month's recorded days, one tap taking
 * the screen to another day — with the jump box ([JumpToTimeDialog]) behind its "Jump to time"
 * button; the timeline below them is a Canvas drawing the day's minute bitmap, the cursor (the
 * finger's truth) and the device's trail behind it; dragging it scrubs, pinching it zooms. This
 * screen is deliberately not unit-tested — the state machine it drives is, in [TimelineState].
 */
@Composable
fun PlaybackScreen(viewModel: PlaybackViewModel) {
    // This composition's cell. A rotation builds another one, and the two halves — the retired
    // composition's teardown and the new one's surface arriving — run in an order nobody controls.
    // The identity is what lets the ViewModel ignore the retired half's callbacks instead of blanking
    // the live surface or stopping the player the new cell just opened.
    val cell = remember { Any() }
    // Leaving the screen must leave the device too: the coordinator pairs this with every handle it
    // opened for us, and a returning surface simply re-opens at the cursor.
    DisposableEffect(cell) {
        onDispose { viewModel.stop(cell) }
    }
    var jumpDialog by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
        Header(viewModel)
        FullscreenCell(viewModel, cell = cell, modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp))
        Strip(viewModel, onJumpToTime = { jumpDialog = true }, modifier = Modifier.padding(top = 8.dp))
        Clocks(viewModel, modifier = Modifier.padding(top = 8.dp))
        Timeline(viewModel, modifier = Modifier.fillMaxWidth().height(96.dp).padding(top = 8.dp))
        CaptureControls(viewModel, modifier = Modifier.padding(top = 8.dp))
        Controls(viewModel, modifier = Modifier.padding(top = 8.dp))
    }

    if (jumpDialog) {
        val day by viewModel.day.collectAsState()
        val cursor by viewModel.timeline.cursor.collectAsState()
        JumpToTimeDialog(
            initialDate = day,
            initialTime = cursor.toLocalTime(),
            onDismiss = { jumpDialog = false },
            onJump = { date, time ->
                viewModel.jumpToTime(date, time)
                jumpDialog = false
            },
        )
    }
}

/** The strip as this screen shows it: its state collected, its taps pointed at the ViewModel. */
@Composable
private fun Strip(viewModel: PlaybackViewModel, onJumpToTime: () -> Unit, modifier: Modifier = Modifier) {
    val month by viewModel.month.collectAsState()
    val monthMask by viewModel.monthMask.collectAsState()
    val day by viewModel.day.collectAsState()
    val today by viewModel.today.collectAsState()
    val failure by viewModel.calendarFailure.collectAsState()

    CalendarStrip(
        month = month,
        recordedDays = monthMask?.days,
        selected = day,
        today = today,
        failure = failure,
        onSelectDay = viewModel::selectDay,
        onShowMonth = viewModel::showMonth,
        onJumpToTime = onJumpToTime,
        onRefresh = viewModel::refresh,
        modifier = modifier,
    )
}

/** Channel, day, and the one thing that went wrong — or the fact that the day is empty. */
@Composable
private fun Header(viewModel: PlaybackViewModel) {
    val channel by viewModel.channel.collectAsState()
    val day by viewModel.day.collectAsState()
    val failure by viewModel.failure.collectAsState()
    val minuteMap by viewModel.timeline.minuteMap.collectAsState()

    Text(text = "Channel $channel · $day", style = MaterialTheme.typography.titleMedium)
    failure?.let { Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (minuteMap != null && minuteMap?.recordedMinutes == null) {
        Text(
            text = "Nothing recorded on $day",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The one cell. The surface's lifetime is the playback's lifetime: arrive, play; die, wait. */
@Composable
private fun FullscreenCell(viewModel: PlaybackViewModel, cell: Any, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            viewModel.onSurfaceAvailable(holder.surface, cell)
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            // The engine re-renders into the same surface; nothing to re-open for.
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            viewModel.onSurfaceDestroyed(cell)
                        }
                    },
                )
            }
        },
    )
}

/** The two clocks, in words: where the finger put the cursor, where the device actually is. */
@Composable
private fun Clocks(viewModel: PlaybackViewModel, modifier: Modifier = Modifier) {
    val cursor by viewModel.timeline.cursor.collectAsState()
    val devicePosition by viewModel.timeline.devicePosition.collectAsState()

    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(text = "cursor ${TIME.format(cursor)}", style = MaterialTheme.typography.bodyMedium)
        Text(
            text = devicePosition?.let { "device ${TIME.format(it)}" } ?: "device —",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The timeline: the day's recording bitmap, the cursor line and the device's trail, over a window
 * the drag and the pinch move — and, while a drag is moving it, the scrub bubble floating over its
 * top edge, pinned to the cursor. One density rules everything here —
 * `pxPerMinute = width / scale.minutesVisible` — and it is the same number the gestures hand to the
 * state machine, so what is drawn under the finger is what the finger asked for.
 */
@Composable
private fun Timeline(viewModel: PlaybackViewModel, modifier: Modifier = Modifier) {
    val timeline = viewModel.timeline
    val day by viewModel.day.collectAsState()
    val windowStart by timeline.windowStart.collectAsState()
    val cursor by timeline.cursor.collectAsState()
    val devicePosition by timeline.devicePosition.collectAsState()
    val scale by timeline.scaleFlow.collectAsState()
    val minuteMap by timeline.minuteMap.collectAsState()
    val preview by viewModel.preview.collectAsState()

    val scheme = MaterialTheme.colorScheme
    val dayStart = day.atStartOfDay()

    BoxWithConstraints(modifier) {
        Canvas(Modifier.fillMaxSize().clipToBounds().timelineGestures(viewModel)) {
            val pxPerMinute = size.width / scale.minutesVisible
            val firstMinute = minutesFrom(dayStart, windowStart)

            // The day's baseline: every minute with nothing on it, drawn once rather than 1440 times.
            drawRect(color = scheme.surfaceVariant, size = size)

            val map = minuteMap
            val recorded = map?.recordedMinutes
            if (map != null && recorded != null) {
                val from = max(recorded.first, max(0, floor(firstMinute).toInt()))
                val to = min(recorded.last, min(MINUTES_PER_DAY - 1, ceil(firstMinute + scale.minutesVisible).toInt()))
                for (minute in from..to) {
                    val type = map[minute]
                    if (type == RecordType.NONE) continue
                    drawRect(
                        color = recordColor(type, scheme),
                        topLeft = Offset(((minute - firstMinute) * pxPerMinute).toFloat(), 0f),
                        // A hair of a pad keeps adjacent recorded minutes from blending into a lighter
                        // seam, but capped so a DAY-scale minute (a pixel wide) does not bleed a third
                        // of itself into its neighbour.
                        size = Size(pxPerMinute + min(1f, pxPerMinute * SEAM_PAD), size.height),
                    )
                }
            }

            // The trail: what the device has actually played, between where it is and where we asked.
            val trailEnd = devicePosition
            if (trailEnd != null) {
                val cursorX = xOf(dayStart, cursor, firstMinute, pxPerMinute)
                val deviceX = xOf(dayStart, trailEnd, firstMinute, pxPerMinute)
                drawRect(
                    color = scheme.primary.copy(alpha = TRAIL_ALPHA),
                    topLeft = Offset(min(cursorX, deviceX), 0f),
                    size = Size(abs(deviceX - cursorX), size.height),
                )
                drawLine(
                    color = scheme.tertiary,
                    start = Offset(deviceX, 0f),
                    end = Offset(deviceX, size.height),
                    strokeWidth = DEVICE_TRAIL_WIDTH.toPx(),
                )
            }

            // The cursor last, on top: it is the truth the rest of the screen is arranged around.
            val cursorX = xOf(dayStart, cursor, firstMinute, pxPerMinute)
            drawLine(
                color = scheme.primary,
                start = Offset(cursorX, 0f),
                end = Offset(cursorX, size.height),
                strokeWidth = CURSOR_WIDTH.toPx(),
            )
        }

        // The bubble floats over the timeline's top edge, pinned to where the finger is, not where
        // the cursor has drifted since: the pin is what the idle fetch is answering for.
        preview?.let { pinned ->
            val pxPerMinute = with(LocalDensity.current) { (maxWidth / scale.minutesVisible).toPx() }
            val firstMinute = minutesFrom(dayStart, windowStart)
            ThumbBubble(preview = pinned, cursorXPx = xOf(dayStart, pinned.at, firstMinute, pxPerMinute))
        }
    }
}

/**
 * The detail's playback controls, in two rows so none of them has to shrink: stepping and speed —
 * the motion of the picture — above pause and the stream. Every ask goes through the ViewModel, so
 * the device sees a step as one coalesced seek and a speed change as one vendor call, whatever the
 * tap rate.
 */
@Composable
private fun Controls(viewModel: PlaybackViewModel, modifier: Modifier = Modifier) {
    val scale by viewModel.timeline.scaleFlow.collectAsState()
    val stream by viewModel.stream.collectAsState()
    val paused by viewModel.paused.collectAsState()
    val speed by viewModel.speed.collectAsState()

    Column(modifier = modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { viewModel.seekBy(-STEP_SECONDS) }) { Text("−${STEP_SECONDS}s") }
            OutlinedButton(onClick = { viewModel.seekBy(STEP_SECONDS) }) { Text("+${STEP_SECONDS}s") }
            OutlinedButton(onClick = viewModel::cycleSpeed) { Text(speed.label) }
            Spacer(Modifier.weight(1f))
            Text(
                text = SCALE_LABELS.getOrElse(scale) { "${scale.minutesVisible} min" },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
        Row(modifier = Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = viewModel::togglePause) { Text(if (paused) "Play" else "Pause") }
            OutlinedButton(onClick = viewModel::toggleStream) { Text(if (stream == PlaybackStream.MAIN) "MAIN" else "SUB") }
        }
    }
}

// ---- gestures ---------------------------------------------------------------

/**
 * Drag scrubs, pinch zooms, on the same canvas, in one hand-rolled loop: the pinch's factor
 * accumulates across a gesture and steps the scale only when it has crossed a whole level, so a
 * slow spread of the fingers costs one zoom level, not forty. A rightward drag moves the day that
 * way, which is the cursor moving earlier — the timeline slides under the finger like any ruler.
 */
private fun Modifier.timelineGestures(viewModel: PlaybackViewModel): Modifier = pointerInput(viewModel) {
    val timeline = viewModel.timeline
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var zoomFactor = 1f
        while (true) {
            val event = awaitPointerEvent()
            val pressed = event.changes.any { it.pressed }
            val pxPerMinute = pixelDensity(widthPx = size.width.toFloat(), timeline = timeline)
            val zoom = event.calculateZoom()
            if (zoom != 1f) {
                zoomFactor *= zoom
                if (zoomFactor >= ZOOM_LEVEL_AT || zoomFactor <= 1f / ZOOM_LEVEL_AT) {
                    viewModel.zoomAt(event.calculateCentroid(useCurrent = true).x, zoomFactor, pxPerMinute)
                    zoomFactor = 1f
                }
            }
            val drag = event.calculatePan().x
            if (drag != 0f) {
                viewModel.scrubBy(-drag, pxPerMinute)
                viewModel.onScrubMove() // the bubble: opens on the first drag event, re-pins on the rest
            }
            event.changes.forEach { if (it.pressed) it.consume() }
            if (!pressed) {
                viewModel.onScrubEnd()
                break
            }
        }
    }
}

/** The density every gesture and every drawn pixel shares: `width / minutesVisible`. */
private fun pixelDensity(widthPx: Float, timeline: TimelineState): Float =
    widthPx / timeline.scaleFlow.value.minutesVisible

// ---- drawing helpers --------------------------------------------------------

private fun minutesFrom(dayStart: LocalDateTime, t: LocalDateTime): Double =
    Duration.between(dayStart, t).toSeconds() / 60.0

private fun xOf(dayStart: LocalDateTime, t: LocalDateTime, firstMinute: Double, pxPerMinute: Float): Float =
    ((minutesFrom(dayStart, t) - firstMinute) * pxPerMinute).toFloat()

private fun recordColor(type: RecordType, scheme: ColorScheme): Color = when (type) {
    RecordType.CONTINUOUS -> scheme.primary
    RecordType.MOTION -> scheme.tertiary
    RecordType.ALARM -> scheme.error
    RecordType.MANUAL -> scheme.secondary
    RecordType.OTHER -> scheme.outline
    RecordType.NONE -> scheme.surfaceVariant
}

private const val MINUTES_PER_DAY = 24 * 60

/** What the detail's step buttons move the clock by: one second, the precision the spec asks for. */
private const val STEP_SECONDS = 1L

/** A pinch must travel this far before it is one zoom level, and the tally starts over after that. */
private const val ZOOM_LEVEL_AT = 1.4f

/** How far a recorded minute may bleed into its neighbour: a quarter of its own width. */
private const val SEAM_PAD = 0.25f

/** The device catching up is drawn faint: a trail, not a second cursor. */
private const val TRAIL_ALPHA = 0.15f

private val CURSOR_WIDTH = 2.dp
private val DEVICE_TRAIL_WIDTH = 2.dp

private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private val SCALE_LABELS = mapOf(
    TimelineScale.DAY to "24 h",
    TimelineScale.HOUR to "1 h",
    TimelineScale.TEN_MIN to "10 min",
    TimelineScale.TWO_MIN to "2 min",
)
