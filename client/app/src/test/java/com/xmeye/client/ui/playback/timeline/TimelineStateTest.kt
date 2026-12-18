package com.xmeye.client.ui.playback.timeline

import com.xmeye.client.domain.model.MinuteMap
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The plan's six pinned behaviours of the two-clock timeline state.
 *
 * The state machine is pure — no Android, no transport — so every test here is synchronous: build a
 * [TimelineState] on a throwaway scope, call the gesture entry points, read the flows. `pxPerMinute`
 * is what a widget of a given width would pass at the current scale, and the tests use the simplest
 * such numbers (1 px per minute at DAY, where the whole day is 1440 px wide).
 */
class TimelineStateTest {

    private val day = LocalDate.of(2026, 12, 15)

    /** The day's whole width at the scale's density: `pxPerMinute * minutesVisible`. */
    private val dayWidthPx = TimelineScale.DAY.minutesVisible.toFloat() // 1440 px at 1 px/minute

    @Test
    fun scrubMovesCursorNoSnap() {
        val state = newState(map = mapWithRecordingAt(minuteOfDay = 10 * 60)) // 10:00 is recorded
        val pxPerMinute = 1f

        // 600.5 minutes is binary-exact in a Float, so this measures snapping, not rounding; the
        // brief's 10:00:03 itself is not representable in a Float delta and can never be asked for
        // exactly — which is why the follow-up drag then adds three seconds on top.
        state.scrubBy(deltaPx = 600.5f * pxPerMinute, pxPerMinute = pxPerMinute) // 10:00:30
        assertEquals(
            "the cursor sits where the finger left it, not on the recorded minute at :00",
            day.atTime(10, 0, 30),
            state.cursor.value,
        )

        state.scrubBy(deltaPx = 0.05f * pxPerMinute, pxPerMinute = pxPerMinute) // a further 3 s
        val cursor = state.cursor.value
        assertEquals(10, cursor.hour)
        assertEquals(0, cursor.minute)
        assertEquals(
            "second-level travel — the 60 s quantization the vendor app never got past " +
                "(the pixel's own float residue is 45 ns, far below anything a frame shows)",
            33,
            cursor.second,
        )
    }

    @Test
    fun scrubClampsToDay() {
        val state = newState()
        val pxPerMinute = 1f

        state.scrubBy(deltaPx = -100_000f, pxPerMinute = pxPerMinute)
        assertEquals("a drag past midnight parks on midnight", day.atStartOfDay(), state.cursor.value)

        state.jumpTo(day.atTime(23, 0))
        state.scrubBy(deltaPx = 100_000f, pxPerMinute = pxPerMinute)
        assertEquals(
            "a drag past the day's last second parks on it — the device cannot play beyond it",
            day.atTime(23, 59, 59),
            state.cursor.value,
        )
    }

    @Test
    fun zoomPreservesFocusTime() {
        val state = newState() // DAY: the window is the whole day from midnight
        val focusPx = (14 * 60 + 32).toFloat() // the pixel showing 14:32 at 1 px/minute

        state.zoomAt(focusPx = focusPx, factor = 4f, pxPerMinute = 1f)

        assertEquals(TimelineScale.HOUR, state.scale)
        val pxPerMinuteAfter = dayWidthPx / TimelineScale.HOUR.minutesVisible
        val focusPxAfter =
            minutesBetween(state.windowStart.value, day.atTime(14, 32)) * pxPerMinuteAfter
        assertEquals(
            "the time under the pinch must stay under it at the new density",
            focusPx.toDouble(),
            focusPxAfter,
            0.01,
        )
        assertEquals(
            "zoom is a view gesture; the cursor is the user's, not the zoom's",
            day.atStartOfDay(),
            state.cursor.value,
        )
    }

    @Test
    fun zoomClampsToScales() {
        val state = newState(scale = TimelineScale.DAY)

        // Every step hands over the density the caller would recompute for the scale it is now at:
        // the same 1440 px widget, divided by that scale's minutes visible.
        state.zoomAt(focusPx = 720f, factor = 100f, pxPerMinute = densityOf(TimelineScale.DAY))
        assertEquals("a huge factor still steps one level per gesture", TimelineScale.HOUR, state.scale)
        state.zoomAt(focusPx = 720f, factor = 100f, pxPerMinute = densityOf(state.scale))
        assertEquals(TimelineScale.TEN_MIN, state.scale)
        state.zoomAt(focusPx = 720f, factor = 100f, pxPerMinute = densityOf(state.scale))
        state.zoomAt(focusPx = 720f, factor = 100f, pxPerMinute = densityOf(state.scale))
        assertEquals("TWO_MIN is the last level in", TimelineScale.TWO_MIN, state.scale)
        state.zoomAt(focusPx = 720f, factor = 100f, pxPerMinute = densityOf(state.scale))
        assertEquals(TimelineScale.TWO_MIN, state.scale)

        state.zoomAt(focusPx = 720f, factor = 0.01f, pxPerMinute = densityOf(state.scale))
        assertEquals("and zooming out steps back one", TimelineScale.TEN_MIN, state.scale)

        val dayWide = newState(scale = TimelineScale.DAY)
        dayWide.zoomAt(focusPx = 0f, factor = 0.01f, pxPerMinute = densityOf(TimelineScale.DAY))
        assertEquals("DAY is the last level out", TimelineScale.DAY, dayWide.scale)
    }

    @Test
    fun twoClockCursorNeverRegresses() {
        val state = newState()
        state.jumpTo(day.atTime(15, 0, 0))

        state.reportDevicePosition(day.atTime(14, 59, 30))

        assertEquals(
            "a device report older than the cursor must never drag the cursor back",
            day.atTime(15, 0, 0),
            state.cursor.value,
        )
        assertEquals(
            "the trail is display-only and shows the device where it really is",
            day.atTime(14, 59, 30),
            state.devicePosition.value,
        )

        state.reportDevicePosition(day.atTime(15, 0, 30))
        assertEquals(
            "nor may a newer report move it — the cursor only ever moves by scrub or jump",
            day.atTime(15, 0, 0),
            state.cursor.value,
        )
        assertEquals(day.atTime(15, 0, 30), state.devicePosition.value)
    }

    @Test
    fun emptyMapRenders() {
        val mapNotFetched = newState(map = null)
        mapNotFetched.scrubBy(deltaPx = 1.5f, pxPerMinute = densityOf(TimelineScale.DAY)) // 1.5 minutes
        assertEquals(
            "a day whose map has not come back yet must not freeze the cursor",
            day.atTime(0, 1, 30),
            mapNotFetched.cursor.value,
        )

        val empty = newState(map = MinuteMap.empty())
        assertNull("a day with nothing recorded has no recorded range", empty.minuteMap.value?.recordedMinutes)
        empty.jumpTo(day.atTime(12, 0))
        assertEquals(day.atTime(12, 0), empty.cursor.value)
        empty.scrubBy(deltaPx = -0.5f, pxPerMinute = densityOf(TimelineScale.DAY)) // half a minute back
        assertEquals(
            "scrubbing a day with no recordings is legal — the user may park in a gap",
            day.atTime(11, 59, 30),
            empty.cursor.value,
        )
    }

    // ---- the calendar's day change ------------------------------------------

    @Test
    fun changeDayMovesEveryClockToTheNewDay() {
        val state = newState(scale = TimelineScale.HOUR, map = mapWithRecordingAt(minuteOfDay = 10 * 60))
        state.jumpTo(day.atTime(15, 0))
        state.reportDevicePosition(day.atTime(14, 59, 30))
        val next = day.plusDays(1)

        state.changeDay(next)

        assertEquals(next, state.day)
        assertEquals("a day the user did not reach by scrub or jump starts at its own midnight", next.atStartOfDay(), state.cursor.value)
        assertEquals("and the window opens on it", next.atStartOfDay(), state.windowStart.value)
        assertEquals("a day jump is a fresh 24 h view, however far in the user was zoomed", TimelineScale.DAY, state.scale)
        assertNull("the day just left must not lend its bitmap to the new one", state.minuteMap.value)
        assertNull("nor its trail: that device report described the previous day's playback", state.devicePosition.value)

        state.jumpTo(next.atTime(23, 0))
        state.scrubBy(deltaPx = 100_000f, pxPerMinute = 1f)
        assertEquals(
            "the day the timeline clamps to is the new one — the old day's bounds are gone",
            next.atTime(23, 59, 59),
            state.cursor.value,
        )
    }

    @Test
    fun changeDayToTheDayAlreadyPlayingChangesNothing() {
        val state = newState(map = mapWithRecordingAt(minuteOfDay = 10 * 60))
        state.jumpTo(day.atTime(15, 0))

        state.changeDay(day)

        assertEquals(
            "re-announcing the playing day must not yank the cursor back to midnight",
            day.atTime(15, 0),
            state.cursor.value,
        )
        assertEquals("and the map on screen stays the map on screen", 10 * 60, state.minuteMap.value?.recordedMinutes?.first)
    }

    // ---- the window: what a zoomed-scale drag does to it ---------------------

    @Test
    fun scrubAtAZoomedScaleTravelsTheWindowWithTheCursor() {
        val state = newState(scale = TimelineScale.HOUR)
        state.jumpTo(day.atTime(2, 0)) // window 01:30..02:30, cursor mid-window
        assertEquals(day.atTime(1, 30), state.windowStart.value)

        state.scrubBy(deltaPx = 10 * densityOf(TimelineScale.HOUR), pxPerMinute = densityOf(TimelineScale.HOUR))

        assertEquals(day.atTime(2, 10), state.cursor.value)
        assertEquals(
            "the window travels by exactly what the cursor managed — the playhead keeps its pixel, " +
                "which is what makes a zoomed scrub feel like dragging the map",
            day.atTime(1, 40),
            state.windowStart.value,
        )
    }

    @Test
    fun scrubPastTheDayEndStopsTheWindowWithTheCursor() {
        val state = newState(scale = TimelineScale.HOUR)
        state.jumpTo(day.atTime(23, 0)) // window 22:30..23:30

        state.scrubBy(deltaPx = 100 * densityOf(TimelineScale.HOUR), pxPerMinute = densityOf(TimelineScale.HOUR)) // 100 minutes

        assertEquals("the cursor parks on the day's last second", day.atTime(23, 59, 59), state.cursor.value)
        assertEquals(
            "the window travels only what the cursor managed, and stops where the day stops",
            day.atTime(23, 0),
            state.windowStart.value,
        )

        state.scrubBy(deltaPx = 100 * densityOf(TimelineScale.HOUR), pxPerMinute = densityOf(TimelineScale.HOUR))
        assertEquals(day.atTime(23, 59, 59), state.cursor.value)
        assertEquals(day.atTime(23, 0), state.windowStart.value)
    }

    @Test
    fun scrubAfterAZoomRightOfTheCursorBringsItBack() {
        val state = newState(scale = TimelineScale.HOUR)
        state.jumpTo(day.atTime(15, 0)) // window 14:30..15:30, cursor mid-window
        state.zoomAt(focusPx = densityOf(TimelineScale.HOUR), factor = 100f, pxPerMinute = densityOf(TimelineScale.HOUR)) // pinch into 14:31

        assertTrue(
            "precondition: the pinch framed a region the cursor is not in",
            state.windowStart.value.plusMinutes(10) <= day.atTime(15, 0),
        )

        state.scrubBy(deltaPx = densityOf(state.scale), pxPerMinute = densityOf(state.scale)) // a one-minute drag

        assertEquals(day.atTime(15, 1), state.cursor.value)
        assertEquals(
            "a zoom may leave the playhead off-frame, but the next drag must bring it back",
            day.atTime(14, 56),
            state.windowStart.value,
        )
    }

    @Test
    fun scrubAfterAZoomLeftOfTheCursorBringsItBack() {
        val state = newState(scale = TimelineScale.HOUR)
        state.jumpTo(day.atTime(15, 0)) // window 14:30..15:30, cursor mid-window
        state.zoomAt(focusPx = 59 * densityOf(TimelineScale.HOUR), factor = 100f, pxPerMinute = densityOf(TimelineScale.HOUR)) // pinch into 15:29

        assertTrue(
            "precondition: the pinch framed a region the cursor is not in",
            state.windowStart.value >= day.atTime(15, 0),
        )

        state.scrubBy(deltaPx = densityOf(state.scale), pxPerMinute = densityOf(state.scale)) // a one-minute drag

        assertEquals(day.atTime(15, 1), state.cursor.value)
        assertEquals(
            "the same rule from the other side: the playhead was before the window's start",
            day.atTime(14, 56),
            state.windowStart.value,
        )
    }

    // ---- helpers -----------------------------------------------------------

    private fun newState(
        scale: TimelineScale = TimelineScale.DAY,
        map: MinuteMap? = null,
    ): TimelineState = TimelineState(day, CoroutineScope(SupervisorJob())).apply {
        this.scale = scale
        minuteMap.value = map
    }

    /** One continuous recording minute among the day's 720 bitmap bytes. */
    private fun mapWithRecordingAt(minuteOfDay: Int): MinuteMap {
        val bytes = ByteArray(24 * 60 / 2)
        bytes[minuteOfDay / 2] = if (minuteOfDay % 2 == 0) 0x03 else (0x03 shl 4).toByte()
        return MinuteMap.fromDeviceBytes(bytes)
    }

    private fun minutesBetween(from: LocalDateTime, to: LocalDateTime): Double =
        Duration.between(from, to).toSeconds() / 60.0

    /** The density a [TimelineScale.minutesVisible]-minute window of [dayWidthPx] would pass in. */
    private fun densityOf(scale: TimelineScale): Float = dayWidthPx / scale.minutesVisible

    private companion object
}
