package com.xmeye.client.transport.funsdk

import android.os.Message
import com.lib.MsgContent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Turns the vendor's fire-and-forget callbacks into suspending request/response calls.
 *
 * The vendor delivers every reply on one shared listener, tagged with the [MsgContent.seq] we sent.
 * This pump keeps the single authoritative `seq -> deferred` registry: a [PumpSession] registers a
 * seq in [PumpSession.await], a callback matching that seq completes it with the session's mapped
 * result. Callback delivery runs on one single-threaded [dispatcher], so replies are processed in
 * order and never race each other; registrations/unregistrations from awaiting coroutines are
 * confined to [ConcurrentHashMap] so a timeout path can never race a delivery.
 *
 * Callbacks nobody waits for — events, foreign seqs, replies after completion or timeout — are
 * dropped on sight and never leak a registration.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FunSdkMessagePump(
    private val api: FunSdkApi,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1),
) {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val pending = ConcurrentHashMap<Int, Entry>()

    private var started = false
    private var hUser = NO_USER

    /**
     * Registers the shared callback listener once and returns the hUser handle to open sessions
     * against; every later call hands back the same handle. Idempotency is what keeps a failed
     * [com.xmeye.client.transport.Transport.login] from wedging the pump for the process: the
     * registration survives the login, so the retry simply comes back here.
     */
    @Synchronized
    fun start(): Int {
        if (started) return hUser
        started = true
        return api.addUser(::onCallback).also { hUser = it }
    }

    /** Unregisters the listener and stops processing callbacks. In-flight awaits time out. */
    @Synchronized
    fun stop() {
        if (started) {
            api.removeUser(hUser)
        }
        started = false
        hUser = NO_USER
        pending.clear()
        scope.cancel()
    }

    /** Opens a conversation for one (hUser, expected msg id) pair, mapping replies into [T]. */
    fun <T> session(hUser: Int, msgId: Int, map: (Message, MsgContent?) -> T): PumpSession<T> =
        PumpSession(this, hUser, msgId, map)

    /** Registrations waiting on a callback; zero when nothing is in flight (leak canary). */
    val pendingCount: Int get() = pending.size

    /** Entry point for the listener registered by [start]; called on the vendor's thread. */
    internal fun onCallback(msg: Message, content: MsgContent?) {
        scope.launch {
            val seq = content?.seq ?: return@launch
            val entry = pending.remove(seq) ?: return@launch
            entry.deferred.complete(runCatching { entry.map(msg, content) })
        }
    }

    internal fun register(seq: Int, entry: Entry) {
        val previous = pending.putIfAbsent(seq, entry)
        if (previous != null) {
            // Two concurrent awaits on one seq would race for a single reply; that's a caller bug,
            // not something the pump should resolve silently.
            throw IllegalStateException(
                "FunSDK seq=$seq is already in flight for msgId=${previous.msgId}",
            )
        }
    }

    /** Removes only [entry], so a rejected registrant cannot evict the await that owns the seq. */
    internal fun unregister(seq: Int, entry: Entry) {
        pending.remove(seq, entry)
    }

    internal class Entry(
        val deferred: CompletableDeferred<Result<Any?>>,
        val map: (Message, MsgContent?) -> Any?,
        val msgId: Int,
    )

    private companion object {
        const val NO_USER = -1
    }
}

/**
 * One (hUser, expected msg id) conversation. Each [await] is a distinct request: it owns its seq
 * from registration until completion, timeout, or cancellation.
 */
class PumpSession<T> internal constructor(
    private val pump: FunSdkMessagePump,
    val hUser: Int,
    val msgId: Int,
    private val map: (Message, MsgContent?) -> T,
) {

    /**
     * Suspends until the callback carrying [seq] arrives, then completes with [map]'s result.
     * Fails with [TimeoutException] if nothing answers within [timeoutMs]; a reply landing after
     * that is dropped. Fails with the mapping exception if [map] itself throws.
     */
    suspend fun await(seq: Int, timeoutMs: Long): Result<T> {
        val deferred = CompletableDeferred<Result<Any?>>()
        val entry = FunSdkMessagePump.Entry(deferred, map, msgId)
        pump.register(seq, entry)

        val outcome = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (e: CancellationException) {
            pump.unregister(seq, entry)
            throw e
        }

        return when (outcome) {
            null -> {
                pump.unregister(seq, entry)
                Result.failure(
                    TimeoutException("no FunSDK callback for msgId=$msgId seq=$seq within ${timeoutMs}ms"),
                )
            }
            else -> {
                @Suppress("UNCHECKED_CAST")
                outcome as Result<T>
            }
        }
    }
}
