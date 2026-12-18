package com.xmeye.client.domain

import java.time.LocalDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Latest-wins seek coalescing: turns a stream of scrub positions into at most one device seek per
 * quiet period.
 *
 * This is the fix for the vendor app's time navigation, which quantizes seeks to 60s and fires one
 * command per scrollbar tick: [request] records the position the user is asking for and [due] emits
 * only once they have held still for [quietPeriod], carrying the *newest* request and discarding
 * every intermediate one. The device sees one command per gesture instead of a hundred.
 *
 * [request] never blocks: it publishes into a conflated channel, so a burst costs one slot no
 * matter how fast the finger moves. The worker runs in the [scope] the caller hands in (the UI
 * scope, or a test scheduler) and lives as long as that scope does; [due] stays collectable for the
 * scope's whole life, so a subscriber added between seeks still sees the next one. Note the worker
 * dies silently if that scope is cancelled — a coalescer whose scope went away accepts requests and
 * never emits, so hand it a scope that outlives the playback session it serves.
 */
class SeekCoalescer(
    private val quietPeriod: Duration = 200.milliseconds,
    scope: CoroutineScope,
) {

    /** Only the newest request matters — an older one is obsolete the instant a newer arrives. */
    private val targets = Channel<LocalDateTime>(capacity = Channel.CONFLATED)

    private val dueFlow = MutableSharedFlow<LocalDateTime>(extraBufferCapacity = 1)

    /** Emits the newest requested target once [quietPeriod] has passed with no newer request. */
    val due: Flow<LocalDateTime> = dueFlow

    init {
        scope.launch {
            while (true) {
                var latest = targets.receive()
                // Every request inside the window replaces `latest` and restarts the window; the
                // first window that stays quiet is the end of the gesture.
                while (true) {
                    val newer = withTimeoutOrNull(quietPeriod) { targets.receive() } ?: break
                    latest = newer
                }
                dueFlow.emit(latest)
            }
        }
    }

    /** Records [target] as the wanted position, replacing any seek that has not been issued yet. */
    fun request(target: LocalDateTime) {
        targets.trySend(target)
    }
}
