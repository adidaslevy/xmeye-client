package com.xmeye.client.ui.playback

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * The jump box: a date and a time, typed, and the whole screen goes there — the spec's "always
 * reachable" way to an exact second that a day's worth of scrubbing would take a while to find.
 *
 * The fields are text, not the platform's pickers: a picker is two more dialogs deep and both of its
 * answers still end in a date and a time this dialog has to validate, so the validation is the whole
 * UI. ISO `yyyy-MM-dd` and `HH:mm:ss` — the formats the device's own reports use — with the confirm
 * button disabled while either field does not parse, so the only thing a tap can ask for is a real
 * moment of a real day. Both start where the screen already is, which is also what makes a small
 * correction ("this time, yesterday") cheaper than a whole entry.
 *
 * Entering hands the pair to [onJump] — [PlaybackViewModel.jumpToTime], which seeks to it on the day
 * it names, changing days if it has to — and closes. Not unit-tested (Compose); the seek it asks for
 * is.
 */
@Composable
fun JumpToTimeDialog(
    initialDate: LocalDate,
    initialTime: LocalTime,
    onDismiss: () -> Unit,
    onJump: (LocalDate, LocalTime) -> Unit,
) {
    var date by remember { mutableStateOf(initialDate.toString()) }
    var time by remember { mutableStateOf(TIME.format(initialTime)) }

    // Parsed on every keystroke: the confirm button is the only place a bad entry can go, and a
    // field that does not parse simply keeps it shut.
    val parsedDate = runCatching { LocalDate.parse(date) }.getOrNull()
    val parsedTime = runCatching { LocalTime.parse(time) }.getOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Jump to date and time") },
        text = {
            Column {
                OutlinedTextField(
                    value = date,
                    onValueChange = { date = it },
                    label = { Text("Date (yyyy-MM-dd)") },
                    isError = parsedDate == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = time,
                    onValueChange = { time = it },
                    label = { Text("Time (HH:mm:ss)") },
                    isError = parsedTime == null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "seeking every playing camera to this moment",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = parsedDate != null && parsedTime != null,
                onClick = { onJump(parsedDate!!, parsedTime!!) },
            ) { Text("Jump") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** The time field's format: the device's own `ON_PLAY_INFO` reports, so a copy-paste of one parses. */
private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
