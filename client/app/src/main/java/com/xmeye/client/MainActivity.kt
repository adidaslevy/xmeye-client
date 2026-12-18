package com.xmeye.client

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.xmeye.client.transport.Channel
import com.xmeye.client.ui.onboarding.OnboardingScreen
import com.xmeye.client.ui.onboarding.OnboardingState
import com.xmeye.client.ui.playback.GridPage
import com.xmeye.client.ui.playback.PlaybackScreen
import com.xmeye.client.ui.playback.PlaybackViewModel
import com.xmeye.client.ui.theme.XmeyeTheme

/**
 * One activity, three screens: onboarding until the device accepts us, the grid of every camera, and
 * the fullscreen detail one tapped cell opens. The ViewModels are the application's, so none of them
 * survives a rotation worse than the others.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as XmeyeApp
        setContent {
            XmeyeTheme {
                when (val state = app.onboarding.state.collectAsState().value) {
                    is OnboardingState.Done -> GridOrPlayback(channels = state.channels, playback = app::playback)
                    else -> OnboardingScreen(app.onboarding)
                }
            }
        }
    }
}

/**
 * The grid until a cell is tapped, then that camera fullscreen; system back goes back to the grid.
 * Which of the two is up lives in the ViewModel ([PlaybackViewModel.fullscreen]), not in a
 * `rememberSaveable` here: the state has to survive a rotation — where it decides whether the fresh
 * composition is a grid or a detail — and it is the ViewModel's own surface callbacks that re-open
 * the player either way.
 *
 * The ViewModel arrives as a provider and is built when playback first becomes reachable, not when
 * the app starts: building it means building the coordinator and fetching a channel's minute map,
 * and nobody sitting on onboarding has asked for either. The provider is the application's own
 * `lazy`, so every later call is the same instance — which is also when the day it plays is chosen
 * (yesterday; the calendar strip moves it from there).
 */
@Composable
private fun GridOrPlayback(channels: List<Channel>, playback: () -> PlaybackViewModel) {
    val viewModel = playback()
    val fullscreen by viewModel.fullscreen.collectAsState()

    if (fullscreen == null) {
        GridPage(viewModel = viewModel)
    } else {
        BackHandler { viewModel.exitFullscreen() }
        PlaybackScreen(viewModel = viewModel)
    }
}
