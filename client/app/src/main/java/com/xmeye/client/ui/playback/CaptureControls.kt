package com.xmeye.client.ui.playback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The detail screen's capture controls: the frame on screen as a snapshot, the stream as a clip.
 *
 * Fullscreen only, because that is the one place a capture means something — the player it addresses
 * is the fullscreen one ([PlaybackViewModel.fullscreen]), and a grid of eight cameras has no single
 * frame to take. The toggle is the device's, not ours: while it reads recording, the engine is
 * writing an mp4, and pressing it again is what closes the file.
 *
 * Both buttons hold still while a capture is out ([PlaybackViewModel.captureBusy]) — a second ask
 * would race the scratch file the first is being written into — and the line under them is the
 * capture's outcome, the user's only word on whether it landed in the gallery.
 */
@Composable
fun CaptureControls(viewModel: PlaybackViewModel, modifier: Modifier = Modifier) {
    val recording by viewModel.recording.collectAsState()
    val busy by viewModel.captureBusy.collectAsState()
    val status by viewModel.captureStatus.collectAsState()

    Column(modifier = modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = viewModel::snapshot, enabled = !busy) { Text("Snapshot") }
            Button(onClick = viewModel::toggleRecording, enabled = !busy) {
                Text(if (recording) "Stop clip" else "Clip")
            }
        }
        status?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
