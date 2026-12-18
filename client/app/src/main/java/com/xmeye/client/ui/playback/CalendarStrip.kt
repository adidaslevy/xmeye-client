package com.xmeye.client.ui.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/**
 * The calendar strip: the month's recording days, seven to a row, over the timeline it navigates.
 *
 * A day cell carries *presence* and nothing else — the device's month query answers one bit per day
 * and no record types — so the tints are exactly three: a day with recordings, the day the device is
 * on, and a day with nothing. Which *kind* of recording a day holds is the timeline's own map to
 * show, drawn per minute underneath; a legend here would be colouring a claim the mask cannot back.
 * The day the screen is playing is ringed, so the strip answers "where am I" as well as "what is
 * there".
 *
 * Tapping a day hands it to [onSelectDay], which lands the whole screen on that day's first recorded
 * minute; the arrows browse months without leaving the day being played; "Jump to time" opens the
 * jump box ([JumpToTimeDialog]) for an exact date and time; "Refresh" asks the device again about
 * the month and the day being played — the way out of a month query that failed, and of a day the
 * device only started recording after the strip had asked about it. A month whose answer has not
 * arrived yet draws no days at all rather than a month of empty ones — an unanswered query is not a
 * month
 * without recordings, and showing it as one would invite a tap that asks the device for nothing.
 * [failure] is what the month query could not do, said here where the strip it stalled is.
 *
 * Not unit-tested (Compose); everything it does goes through [PlaybackViewModel], and that is.
 */
@Composable
fun CalendarStrip(
    month: YearMonth,
    /** The month's recorded day numbers, 1-based; null while the month's query is still out. */
    recordedDays: Set<Int>?,
    selected: LocalDate,
    today: LocalDate,
    failure: String?,
    onSelectDay: (LocalDate) -> Unit,
    onShowMonth: (YearMonth) -> Unit,
    onJumpToTime: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = { onShowMonth(month.minusMonths(1)) }) { Text("‹") }
            Text(
                text = month.month.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " " + month.year,
                style = MaterialTheme.typography.titleSmall,
            )
            TextButton(onClick = { onShowMonth(month.plusMonths(1)) }) { Text("›") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRefresh) { Text("Refresh") }
            TextButton(onClick = onJumpToTime) { Text("Jump to time") }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            WEEKDAYS.forEach { day ->
                Text(
                    text = day.getDisplayName(TextStyle.NARROW, Locale.getDefault()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (recordedDays == null) {
            Text(
                text = "asking the device what $month holds…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        } else {
            weeksOf(month).forEach { week ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    week.forEach { day ->
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            day?.let {
                                DayCell(
                                    day = it,
                                    recorded = it.dayOfMonth in recordedDays,
                                    isToday = it == today,
                                    isSelected = it == selected,
                                    onSelect = onSelectDay,
                                )
                            }
                        }
                    }
                }
            }
        }
        failure?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** One day of the strip: its number, its tint, and the tap that takes the screen there. */
@Composable
private fun DayCell(
    day: LocalDate,
    recorded: Boolean,
    isToday: Boolean,
    isSelected: Boolean,
    onSelect: (LocalDate) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val background: Color
    val content: Color
    when {
        isToday -> {
            background = scheme.primary
            content = scheme.onPrimary
        }
        recorded -> {
            background = scheme.surface
            content = scheme.onSurface
        }
        else -> {
            background = scheme.surfaceVariant
            content = scheme.onSurfaceVariant
        }
    }
    Box(
        modifier = Modifier
            .size(CELL)
            .background(background, CircleShape)
            .then(if (isSelected) Modifier.border(RING, scheme.outline, CircleShape) else Modifier)
            .clickable { onSelect(day) },
        contentAlignment = Alignment.Center,
    ) {
        Text(text = day.dayOfMonth.toString(), style = MaterialTheme.typography.labelSmall, color = content)
    }
}

/** The month's days as weeks of seven, Monday first, a `null` where the week has no day of this month. */
private fun weeksOf(month: YearMonth): List<List<LocalDate?>> {
    val leading = month.atDay(1).dayOfWeek.value - DayOfWeek.MONDAY.value
    val days = List<LocalDate?>(leading) { null } + (1..month.lengthOfMonth()).map { month.atDay(it) }
    return days.chunked(WEEK)
}

private const val WEEK = 7

/** The strip's header, Monday first to match [weeksOf]. */
private val WEEKDAYS = listOf(
    DayOfWeek.MONDAY,
    DayOfWeek.TUESDAY,
    DayOfWeek.WEDNESDAY,
    DayOfWeek.THURSDAY,
    DayOfWeek.FRIDAY,
    DayOfWeek.SATURDAY,
    DayOfWeek.SUNDAY,
)

private val CELL = 32.dp
private val RING = 2.dp
