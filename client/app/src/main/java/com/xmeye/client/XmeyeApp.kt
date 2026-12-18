package com.xmeye.client

import android.app.Application
import android.content.SharedPreferences
import com.xmeye.client.domain.CalendarRepository
import com.xmeye.client.domain.Captures
import com.xmeye.client.domain.GridCoordinator
import com.xmeye.client.domain.MediaStoreCaptureSaver
import com.xmeye.client.domain.ThumbCache
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.Transport
import com.xmeye.client.transport.funsdk.FunSdkBridge
import com.xmeye.client.transport.funsdk.FunSdkMessagePump
import com.xmeye.client.transport.funsdk.FunSdkTransport
import com.xmeye.client.ui.onboarding.CredentialStore
import com.xmeye.client.ui.onboarding.OnboardingState
import com.xmeye.client.ui.onboarding.OnboardingViewModel
import com.xmeye.client.ui.playback.PlaybackViewModel
import com.xmeye.client.ui.playback.timeline.TimelineState
import java.io.File
import java.nio.file.Paths
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Hand-rolled composition root (no DI framework): the device connection and the ViewModels live
 * here because all of them must outlive an activity — login is once per [Transport] instance, a
 * configuration change must not ask the user for their password again, and the playback
 * coordinator's handles would leak an open stream per rotation if they died with the screen.
 */
class XmeyeApp : Application() {

    /** One bridge for pump and transport, so both share its Looper thread. */
    private val bridge by lazy { FunSdkBridge() }

    /** The vendor transport, held concretely so the wiring below can reach its session handles. */
    private val funSdkTransport: FunSdkTransport by lazy {
        FunSdkTransport(
            api = bridge,
            pump = FunSdkMessagePump(bridge),
            ioDispatcher = Dispatchers.IO,
            filesDir = filesDir.absolutePath,
        )
    }

    val transport: Transport get() = funSdkTransport

    /** Everything playback runs on — the coordinator's cell actors live and die with this. */
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val onboarding: OnboardingViewModel by lazy {
        OnboardingViewModel(transport, SharedPreferencesCredentialStore(getSharedPreferences(PREFS_FILE, MODE_PRIVATE)))
    }

    /**
     * The playback screen's wiring: one coordinator for the day, one timeline, one ViewModel.
     *
     * Constructed on the first playback entry, not when the app starts: MainActivity hands the
     * screen `app::playback` as a provider, so sitting on the channel list builds nothing and asks
     * the device for nothing. The day is the yesterday of that first entry — the manual device pass
     * plays yesterday's recordings, and a day with no recordings would give the timeline nothing to
     * draw — and the calendar strip moves it from there ([PlaybackViewModel.selectDay]). All
     * timestamps stay naive device-local time, per the spec's time convention.
     *
     * `maxConcurrent` is [MAX_CONCURRENT_UNTIL_THE_SPIKE] because the Day-1 spike (the relay's real
     * concurrent-session cap) has not run yet; this is the wiring site the measured number replaces.
     *
     * The thumb cache is wired here because it speaks raw FunSDK — it needs the session's hUser and
     * device id, and only login produces those, which is exactly when this screen becomes reachable
     * (`MainActivity` routes to playback off `OnboardingState.Done`). Its JPEGs are per-device, so
     * the directory is named after the device: the serial for readability, hashed so that two
     * serials can never collapse into one directory and serve each other's frames — a serial we did
     * not write is also not something to put raw in a path. Whether this firmware serves brief
     * images at all is still the spike's question — the cache ships optimistic, and the fallback
     * flip is this line's `briefImagesSupported = false`.
     */
    val playback: PlaybackViewModel by lazy {
        // Playback is reachable only after login (`MainActivity` routes here off `OnboardingState.Done`),
        // which is also when the device has reported the channels the grid is made of.
        val channels = (onboarding.state.value as? OnboardingState.Done)?.channels ?: emptyList()
        val timeline = TimelineState(day = LocalDate.now().minusDays(1), scope = playbackScope)
        val coordinator = GridCoordinator(
            transport = transport,
            day = timeline.day,
            scope = playbackScope,
            maxConcurrent = MAX_CONCURRENT_UNTIL_THE_SPIKE, // T4 spike replaces
        )
        val session = checkNotNull(funSdkTransport.session) {
            "playback is reachable only after login, so the device session must exist"
        }
        val thumbs = ThumbCache(
            api = bridge,
            hUser = session.hUser,
            devId = session.devId,
            // `String.hashCode` is the documented, stable-across-JVMs formula, and `%08x` renders
            // negatives as eight hex digits — one directory per device, whatever the serial holds.
            cacheDir = File(
                cacheDir,
                "thumbs/" + session.devId.map { if (it.isLetterOrDigit() || it in "-_.") it else '_' }
                    .joinToString("") + "-%08x".format(session.devId.hashCode()),
            ).toPath(),
            scope = playbackScope,
            ioDispatcher = Dispatchers.IO,
        )
        PlaybackViewModel(
            coordinator = coordinator,
            repo = CalendarRepository(transport, playbackScope),
            timeline = timeline,
            channels = channels,
            thumbs = thumbs,
            captures = Captures(
                // The vendor engine writes captures itself, by path, so it needs a directory it can
                // always reach: the app's own cache — no storage permission, and the files are
                // scratch anyway, moved into the media store the moment they are finished.
                workDir = Paths.get(cacheDir.absolutePath, "captures"),
                saver = MediaStoreCaptureSaver.from(this),
                ioDispatcher = Dispatchers.IO,
            ),
            scope = playbackScope,
        )
    }

    private companion object {
        const val PREFS_FILE = "device"

        /**
         * How many playback sessions the grid may hold at once, until the Day-1 spike says what the
         * P2P relay really sustains: T4 spike replaces — one line here, and the grid degrades to it
         * (visible cells starved from the bottom) instead of buffering everything.
         */
        const val MAX_CONCURRENT_UNTIL_THE_SPIKE = 8
    }

    /**
     * Persists the credentials of a login that succeeded, under the brief's keys, on the app's
     * private storage (`allowBackup="false"`), and reads them back for the next launch's auto-login.
     * The password never reaches a log.
     */
    private class SharedPreferencesCredentialStore(private val prefs: SharedPreferences) : CredentialStore {
        override fun save(serial: String, password: String) {
            prefs.edit().putString(KEY_SERIAL, serial).putString(KEY_PASSWORD, password).apply()
        }

        override fun load(): DeviceCredentials? {
            val serial = prefs.getString(KEY_SERIAL, null) ?: return null
            val password = prefs.getString(KEY_PASSWORD, null) ?: return null
            return DeviceCredentials(serial, password)
        }

        private companion object {
            const val KEY_SERIAL = "sn"
            const val KEY_PASSWORD = "devPwd"
        }
    }
}
