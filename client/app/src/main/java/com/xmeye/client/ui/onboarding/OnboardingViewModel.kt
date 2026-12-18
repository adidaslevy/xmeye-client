package com.xmeye.client.ui.onboarding

import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.Transport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Where onboarding stands: one screen, one device, no accounts. */
sealed interface OnboardingState {
    data object Idle : OnboardingState
    data object Connecting : OnboardingState
    data class Done(val channels: List<Channel>) : OnboardingState
    data class Error(val message: String) : OnboardingState
}

/**
 * Where the credentials that just logged in go — and where the next launch reads them back from.
 * The app implements it with `SharedPreferences` (keys `sn` / `devPwd`, private storage); tests
 * substitute a recorder. Kept as a seam so this ViewModel never touches an android context.
 *
 * [load] returns null for a first run: nothing has been stored, so onboarding shows as always.
 */
interface CredentialStore {
    fun save(serial: String, password: String)

    /** The credentials of the last accepted login, or null when none were ever stored. */
    fun load(): DeviceCredentials?
}

/**
 * One text field: its text, and the inline message shown beneath it.
 *
 * Plain [StateFlow]s rather than Compose state so the ViewModel stays framework-free — the screen
 * collects, the JVM tests read values directly. [inlineError] defaults to none, for a field whose
 * only rule is already spoken by the disabled button.
 */
class StringField(private val inlineError: (text: String) -> String? = { null }) {

    private val _text = MutableStateFlow("")
    private val _error = MutableStateFlow<String?>(null)

    val text: StateFlow<String> = _text

    /** Why the current text is unusable, or null. An empty field says nothing — connect is simply off. */
    val error: StateFlow<String?> = _error

    fun onChange(text: String) {
        _text.value = text
        _error.value = inlineError(text)
    }
}

/**
 * The only login surface in the app: serial number and device password, entered once, no accounts.
 *
 * [connect] registers the device through the transport, and persists the credentials only once the
 * device has accepted them — a failed login leaves nothing behind. Failure messages come from
 * [TransportException] (code and operation, never credentials) or the pump's timeout; a fault from
 * the vendor's native half — an `Error`, not an `Exception` — lands in the same inline message
 * rather than crashing the screen, on the restore path most of all, where a crash would be a
 * launch crash-loop ([login]).
 *
 * Construction restores what a previous accepted login stored ([CredentialStore.load]) and logs in
 * with it, so a relaunch lands on the channel grid without re-prompting — "entered once" covers the
 * whole process lifetime, not just the first one. On a failed restore the screen is the ordinary
 * onboarding form with the serial already typed in: the password does not come back into its field,
 * so a re-entry is asked for before [connect] can run again. What is stored is *not* dropped on
 * that failure — the likeliest cause is a device that is merely unreachable, and wiping good
 * credentials for it would turn every offline relaunch into a re-prompt; the next accepted login
 * overwrites them anyway.
 */
class OnboardingViewModel(
    private val transport: Transport,
    private val store: CredentialStore,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    // Deliberately not trimmed: the device matches the serial byte for byte, and a stray space is
    // the user's typo to see, not something to silently log in with.
    val sn = StringField(::serialError)

    /** No inline message of its own: the only rule (non-empty) is the disabled Connect button. */
    val password = StringField()

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _state = MutableStateFlow<OnboardingState>(OnboardingState.Idle)
    val state: StateFlow<OnboardingState> = _state

    /** Connect is grey until the serial matches a known shape and the password is non-empty. */
    val canConnect: StateFlow<Boolean> =
        combine(sn.text, password.text) { serial, pwd -> isSerial(serial) && pwd.isNotEmpty() }
            .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * Reads back the credentials a previous accepted login left behind and logs in with them.
     *
     * Runs from the constructor, before anything can collect [state]: a relaunch is [Connecting]
     * from its first frame, so no idle onboarding form ever flashes on the way to the grid. Only
     * the serial goes back into its field — the password does not, so the failure path asks for a
     * re-entry rather than silently reusing a credential that just did not work — and nothing is
     * saved again on the way up: these credentials already succeeded once, so there is nothing new
     * to persist.
     */
    init {
        when (val restored = store.load()) {
            null -> {}
            else -> {
                sn.onChange(restored.serial)
                _state.value = OnboardingState.Connecting
                login(restored, saveOnSuccess = false)
            }
        }
    }

    fun connect() {
        // The guard and the Connecting write are one step on the caller's thread, so two taps in a
        // single frame cannot both read Idle and both launch: the loser of that race would land
        // after the winner and overwrite its Done with an error, bouncing the user off Home.
        if (!canConnect.value || _state.value == OnboardingState.Connecting) return
        _state.value = OnboardingState.Connecting
        login(DeviceCredentials(serial = sn.text.value, password = password.text.value), saveOnSuccess = true)
    }

    /**
     * The one login the screen can make, from either of its two entries — [connect]'s tap and the
     * constructor's restore — so both answers are the same answer. A success stores only what the
     * caller asks it to: a restored login's credentials already succeeded once, so there is nothing
     * new to persist.
     *
     * The catch is [Throwable], not [Exception]: the vendor's native half faults as an *Error*
     * (`UnsatisfiedLinkError` from an engine install that never made it onto the phone), and on the
     * restore path that would otherwise crash before any UI exists — a broken install turned into a
     * launch crash-loop, which is the one thing a login screen must never be. The Error becomes the
     * ordinary inline failure, and the form comes back prefilled.
     */
    private fun login(credentials: DeviceCredentials, saveOnSuccess: Boolean) {
        scope.launch {
            try {
                val channels = transport.login(credentials)
                if (saveOnSuccess) store.save(credentials.serial, credentials.password)
                _state.value = OnboardingState.Done(channels)
            } catch (e: CancellationException) {
                throw e
            } catch (fault: Throwable) {
                // A fault with no message of its own (some Errors have none) still has to say
                // something: the class name is the honest line where "the device did not answer"
                // would be a lie. Nothing here can carry the credentials — the fault is the
                // vendor's, and its messages never name them.
                _state.value = OnboardingState.Error(fault.message ?: fault.javaClass.simpleName)
            }
        }
    }

    /**
     * Stops an in-flight login and closes the scope. The app keeps this ViewModel for the whole
     * process and never calls it; a host that does let go of onboarding should.
     */
    fun cancel() {
        scope.cancel()
    }

    private companion object {
        /** The vendor's own serial shapes (from the device RE): 16 lowercase hex or 20 alphanumeric. */
        val SN_16_HEX = Regex("^[a-f0-9]{16}$")
        val SN_20_ALNUM = Regex("^[a-z0-9]{20}$")

        fun isSerial(text: String) = SN_16_HEX.matches(text) || SN_20_ALNUM.matches(text)

        fun serialError(text: String): String? = when {
            text.isEmpty() -> null // nothing typed yet: the disabled button is the whole message
            isSerial(text) -> null
            else -> "Serial is 16 hex digits (0-9, a-f) or 20 letters and digits"
        }
    }
}
