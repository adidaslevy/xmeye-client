package com.xmeye.client.ui.onboarding

import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.Transport
import com.xmeye.client.transport.TransportException
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {

    // Synthetic values only — real credentials are entered on the device and never appear in a fixture.
    private val sn16 = "0123456789abcdef"
    private val sn20 = "abcdefghij0123456789"
    private val password = "synthetic-password"

    @Test
    fun rejectsMalformedSerial() = runTest {
        val vm = viewModel()
        vm.password.onChange(password)

        vm.sn.onChange("ABC123")

        assertFalse("a serial that is neither 16 hex nor 20 alnum must not enable connect", vm.canConnect.value)
        assertTrue("the field must say what is wrong with the text", vm.sn.error.value != null)
        vm.connect()
        assertEquals("a disabled connect must never reach the device", 0, transport.logins)
    }

    @Test
    fun accepts16HexSerial() = runTest {
        val vm = viewModel()
        vm.sn.onChange(sn16)
        assertFalse("a valid serial alone is not enough — the password is required", vm.canConnect.value)

        vm.password.onChange(password)

        assertTrue(vm.canConnect.value)
        assertNull(vm.sn.error.value)
    }

    @Test
    fun accepts20AlnumSerial() = runTest {
        val vm = viewModel()

        vm.sn.onChange(sn20)
        vm.password.onChange(password)

        assertTrue(vm.canConnect.value)
        assertNull(vm.sn.error.value)
    }

    @Test
    fun connectErrorSurfaces() = runTest {
        val failure = TransportException(-20011, "device registration failed with FunSDK error -20011")
        val vm = viewModel(listOf(Result.failure(failure)))
        vm.sn.onChange(sn16)
        vm.password.onChange(password)

        vm.connect()

        val state = vm.state.value as OnboardingState.Error
        assertEquals(failure.message, state.message)
        assertFalse("an error must never carry the password", state.message.contains(password))
        assertEquals("a failed login must not be stored", 0, store.saved.size)
    }

    @Test
    fun connectSuccessStoresCredentials() = runTest {
        val channels = listOf(Channel(0, "Camera 1"), Channel(1, "Camera 2"))
        val vm = viewModel(listOf(Result.success(channels)))
        vm.sn.onChange(sn16)
        vm.password.onChange(password)

        vm.connect()

        assertEquals(OnboardingState.Done(channels), vm.state.value)
        assertEquals("credentials are persisted exactly once, after the device accepted them", listOf(sn16 to password), store.saved)
        assertEquals("one login per connect", 1, transport.logins)
        assertEquals(sn16, transport.loginsOf.single().serial)
    }

    @Test
    fun reconnectAfterAFailedLoginSucceeds() = runTest {
        val message = "device registration failed with FunSDK error -22"
        val channels = listOf(Channel(0, "Camera 1"), Channel(1, "Camera 2"))
        val vm = viewModel(listOf(Result.failure(TransportException(-22, message)), Result.success(channels)))
        vm.sn.onChange(sn16)
        vm.password.onChange(password)

        vm.connect()

        assertEquals(OnboardingState.Error(message), vm.state.value)
        assertTrue("a refused login leaves nothing stored", store.saved.isEmpty())

        vm.connect()

        assertEquals("the retry must land on Home, not on a second error", OnboardingState.Done(channels), vm.state.value)
        assertEquals("both attempts reached the device", 2, transport.logins)
        assertEquals("only the accepted login is stored", listOf(sn16 to password), store.saved)
    }

    @Test
    fun autoLoginSucceedsWithoutShowingOnboarding() = runTest {
        val channels = listOf(Channel(0, "Camera 1"), Channel(1, "Camera 2"))
        val vm = viewModel(listOf(Result.success(channels)), stored = sn16 to password)

        // Nothing typed and nothing tapped: the constructor alone restores the stored credentials
        // and logs in, so a relaunch lands on Home without ever seeing the form.
        assertEquals(OnboardingState.Done(channels), vm.state.value)
        assertEquals("one login, with the stored credentials", 1, transport.logins)
        assertEquals(sn16, transport.loginsOf.single().serial)
        assertEquals("a restored login has nothing new to persist", 0, store.saved.size)
        assertEquals("the serial is the form's prefill, ready for the path back", sn16, vm.sn.text.value)
        assertTrue("the password is never typed back into the field", vm.password.text.value.isEmpty())
    }

    @Test
    fun autoLoginFailureShowsPrefilledOnboarding() = runTest {
        val failure = TransportException(-20011, "device registration failed with FunSDK error -20011")
        val vm = viewModel(listOf(Result.failure(failure)), stored = sn16 to password)

        val state = vm.state.value as OnboardingState.Error
        assertEquals("the vendor's own failure explains itself, in place", failure.message, state.message)
        assertFalse("an error must never carry the password", state.message.contains(password))
        assertEquals("only the serial comes back", sn16, vm.sn.text.value)
        assertTrue("the stored password must not be restored into the field", vm.password.text.value.isEmpty())
        assertFalse("connect stays off until the password is re-entered", vm.canConnect.value)
        assertEquals("a failed restore does not clear what is stored", 0, store.saved.size)
    }

    @Test
    fun anEngineFaultAtAutoLoginShowsTheFormInsteadOfCrashing() = runTest {
        // The shape T2 has not ruled out yet: the vendor's native library is not on this phone, and
        // the fault is an Error, not an Exception — reaching it on a relaunch must not be a crash,
        // or a broken install becomes a boot loop before any UI exists.
        val fault = UnsatisfiedLinkError("dlopen failed: library \"libfunsdk.so\" not found")
        val vm = viewModel(listOf(Result.failure(fault)), stored = sn16 to password)

        val state = vm.state.value as OnboardingState.Error
        assertEquals("the fault says what actually broke", fault.message, state.message)
        assertFalse("an error must never carry the password", state.message.contains(password))
        assertEquals("the path back is the form, serial prefilled", sn16, vm.sn.text.value)
        assertTrue("the password is re-entry only", vm.password.text.value.isEmpty())
        assertFalse("connect stays off until it is typed", vm.canConnect.value)
        assertEquals("the store keeps what it had — wiping it would punish a reinstall", 0, store.saved.size)
    }

    @Test
    fun anEngineFaultOnInteractiveConnectShowsTheErrorLineToo() = runTest {
        val fault = UnsatisfiedLinkError("dlopen failed: library \"libfunsdk.so\" not found")
        val vm = viewModel(listOf(Result.failure(fault)))
        vm.sn.onChange(sn16)
        vm.password.onChange(password)

        vm.connect()

        val state = vm.state.value as OnboardingState.Error
        assertEquals("the same fault is the same answer from a tap as from a relaunch", fault.message, state.message)
        assertFalse("and no credentials are stored for a login that never succeeded", store.saved.isNotEmpty())
    }

    @Test
    fun doubleTapWhileConnectingStartsOneLogin() = runTest {
        val gate = CompletableDeferred<Unit>()
        val channels = listOf(Channel(0, "Camera 1"))
        val vm = viewModel(
            listOf(Result.success(channels)),
            gate = gate,
            dispatcher = StandardTestDispatcher(testScheduler), // holds connect() until the test runs it
        )
        vm.sn.onChange(sn16)
        vm.password.onChange(password)
        runCurrent() // canConnect is combined on the VM's own scope; give it a scheduler pass
        assertTrue(vm.canConnect.value)

        // Both taps back to back, before the scheduler runs anything — the shape the fix exists for:
        // neither coroutine has started, so tap two must be refused by state, not by the queue.
        vm.connect()
        vm.connect()

        runCurrent()

        // This counter is the discriminator. With the Connecting write back inside the launch, both
        // taps read Idle and queue two coroutines, and this very assert fails with "expected:<1> but
        // was:<2>" — nothing subtler is needed. The gate only proves the survivor is the login that
        // gets to finish and land on Done.
        assertEquals("the double tap must not reach the device twice", 1, transport.logins)
        assertEquals(OnboardingState.Connecting, vm.state.value)

        gate.complete(Unit)
        runCurrent()

        assertEquals(OnboardingState.Done(channels), vm.state.value)
        assertEquals("exactly one login in total", 1, transport.logins)
    }

    // ---- helpers -----------------------------------------------------------

    private lateinit var transport: FakeTransport
    private lateinit var store: RecordingStore

    private fun TestScope.viewModel(
        results: List<Result<List<Channel>>> = listOf(Result.success(listOf(Channel(0, "Camera 1")))),
        gate: CompletableDeferred<Unit>? = null,
        dispatcher: CoroutineDispatcher = UnconfinedTestDispatcher(testScheduler),
        stored: Pair<String, String>? = null,
    ): OnboardingViewModel {
        transport = FakeTransport(results, gate)
        store = RecordingStore(stored)
        return OnboardingViewModel(transport, store, dispatcher)
    }

    /**
     * Counts login calls and replays the scripted results, one per login (a call past the script is
     * a loud failure). Onboarding touches no other Transport method.
     */
    private class FakeTransport(
        results: List<Result<List<Channel>>>,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : Transport {
        var logins = 0
        val loginsOf = mutableListOf<DeviceCredentials>()
        private val scripted = results.toList()

        /** Lets a suspended [Transport.login] finish — the test's hand on the clock. */
        fun release() {
            gate?.complete(Unit)
        }

        override suspend fun login(device: DeviceCredentials): List<Channel> {
            logins++
            loginsOf += device
            gate?.await()
            val result = scripted.getOrNull(logins - 1)
                ?: throw AssertionError("unexpected login #$logins (${scripted.size} scripted)")
            return result.getOrThrow()
        }

        override suspend fun monthMask(month: YearMonth) =
            throw AssertionError("onboarding must not query the calendar")

        override suspend fun minuteMap(channel: Int, day: LocalDate) =
            throw AssertionError("onboarding must not query minute maps")

        override suspend fun segments(channel: Int, day: LocalDate) =
            throw AssertionError("onboarding must not query segments")

        override fun openPlayback(
            channel: Int,
            day: LocalDate,
            startAt: LocalTime,
            surface: android.view.Surface,
            stream: com.xmeye.client.transport.PlaybackStream,
        ) = throw AssertionError("onboarding must not play back")
    }

    /** [loadable] is what a relaunch would find on disk; null is the first-run empty store. */
    private class RecordingStore(private val loadable: Pair<String, String>? = null) : CredentialStore {
        val saved = mutableListOf<Pair<String, String>>()

        override fun load(): DeviceCredentials? =
            loadable?.let { (serial, password) -> DeviceCredentials(serial, password) }

        override fun save(serial: String, password: String) {
            saved += serial to password
        }
    }
}
