package com.xmeye.client.domain

import android.view.Surface
import com.xmeye.client.transport.PlaybackHandle
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.Transport
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Viewport-driven playback policy for the recording grid: decides which of the 5-8 cells play, which
 * stop, and where the grid's clock sits.
 *
 * Every cell owns one actor — a single coroutine draining a mailbox — and *everything* a cell does to
 * its handle (open, seek, pause, resume, stop) is one of that mailbox's messages. A control can
 * therefore never interleave with a stop on the same handle: the actor awaits [PlaybackHandle.stop]
 * before it touches the next message, and it clears the handle first, so a message queued behind a
 * stop finds nothing to address. That serialization is what makes the handle's own post-stop guard
 * sufficient — it is the contract [com.xmeye.client.transport.funsdk.FunSdkPlaybackHandle] defers to.
 *
 * The same confinement is why each handle gets its own [SeekCoalescer]: the coalescer is created with
 * a job that dies with the handle, its `due` flow is collected from the moment the handle opens, and
 * the seek it emits travels through the mailbox like every other control.
 *
 * Policy (the plan's spec): the visible cells play first, on [PlaybackStream.SUB]; the cap covers
 * *live* handles, not just visible ones, so a cell still playing out its [gracePeriod] off-screen is
 * the first to give up its slot when a newly visible cell needs one — off-screen stops first, visible
 * cells degrade only when nothing off-screen is left to evict. A visible cell beyond the cap degrades
 * to *stopped* — never opened, never buffered. Grace exists so a fling does not churn players; it is
 * honored whenever nothing is waiting for the slot.
 *
 * The [day] is mutable ([changeDay]) because a handle's start is a *day-scoped* device call: the
 * vendor window a handle is opened with runs from that day's [at] to that day's end, so a re-open
 * after the user picked another day must carry the new one or it plays yesterday behind a cursor on
 * today. Handles already live are not re-opened — a seek is absolute time and crosses days — but
 * every open issued after the change opens the new day.
 */
class GridCoordinator(
    private val transport: Transport,
    day: LocalDate,
    private val scope: CoroutineScope,
    private val maxConcurrent: Int = 8, // replaced by the spike-measured cap at the wiring site
    private val gracePeriod: Duration = 3.seconds,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Where a cell renders. The grid UI's Surfaces arrive after the scroll does, so this may answer
     * null and the cell simply waits. Like [com.xmeye.client.transport.funsdk.FunSdkApi], the seam
     * speaks `Any` rather than [Surface] so JVM tests can stand a plain object in for one.
     */
    private val surfaceFor: (channel: Int) -> Any? = { null },
    /**
     * The open seam. Tests cannot build a [Surface], so they inject a factory and never construct a
     * real handle; the default is exactly [Transport.openPlayback]. The [day] travels with the call
     * rather than being captured, because it is the one argument that moves under the factory:
     * [changeDay] rewrites it and the next open must see the new value.
     */
    private val openHandle: (channel: Int, day: LocalDate, at: LocalTime, surface: Any, stream: PlaybackStream) -> PlaybackHandle =
        { channel, day, at, surface, stream ->
            transport.openPlayback(channel, day, at, surface as Surface, stream)
        },
) {

    init {
        require(maxConcurrent >= 1) { "a grid that admits no cell can never play anything, was $maxConcurrent" }
    }

    /**
     * The day every open plays. `@Volatile` because the write ([changeDay], on the caller's main
     * thread) and the read (a cell actor, inside the [ioDispatcher] hop it makes the open in) are on
     * different threads: without the guarantee, a legal stale read re-opens the day just left behind
     * a cursor on the new one. The read happens at the device call, never before the hop — the
     * ordering is what `aDayChangedWhileAnOpenIsInFlightAppliesToThatOpen` pins.
     */
    @Volatile
    private var day: LocalDate = day

    private val sharedPositionFlow = MutableStateFlow<LocalDateTime?>(null)

    /** The reconciled grid clock: the newest position of the furthest-ahead live cell. */
    val sharedPosition: StateFlow<LocalDateTime?> = sharedPositionFlow

    private val targetClockFlow = MutableStateFlow<LocalDateTime?>(null)

    /** Where the grid is meant to be: [seekAll] moves it, and a newly opened cell starts there. */
    val targetClock: StateFlow<LocalDateTime?> = targetClockFlow

    /** Everything a cell could not do: a rejected start, a refused control or stop, a cell with no surface. */
    private val cellFailuresFlow = MutableSharedFlow<Throwable>(extraBufferCapacity = 8)
    val cellFailures: SharedFlow<Throwable> = cellFailuresFlow

    private val cells = ConcurrentHashMap<Int, Cell>()
    private var fullscreen: Cell? = null

    /** Guards [fullscreen] and the position table; nothing inside either suspends. */
    private val lock = Any()
    private val positions = HashMap<Cell, LocalDateTime>()

    /**
     * The cells holding a live handle — or a slot reserved for one — keyed by the cell itself, not by
     * its channel: two cells can hold the same channel across a stopAll and a re-visible, and the old
     * cell's teardown must not delete the new cell's entry. The value is the grace sequence the cell
     * is currently serving, or [NOT_GRACED]. Written by the cell's own actor, or reserved by a plan
     * on the caller thread before the open it granted can come back.
     */
    private val live = ConcurrentHashMap<Cell, Long>()

    /** Orders grace periods: the longest-graced cell is the first to lose its slot. */
    private val graceIssued = AtomicLong()

    /**
     * The viewport changed: the listed cells should play, in this order, up to [maxConcurrent] of
     * them; every cell not listed stops once its grace period passes.
     *
     * The cap counts handles that are live — or reserved — not ids that are visible: a cell still
     * playing out its grace off-screen is holding a slot, and a newly visible cell that needs one
     * takes it from the longest-graced such cell at once. Grace is honored whenever nobody is waiting
     * for the slot.
     *
     * The slots granted here are *reserved* on this thread before any of it is sent, so two scrolls
     * in one frame cannot both grant from the same free capacity: the second sees the first's
     * reservations even though no open has come back yet.
     */
    fun setVisible(ids: Collection<Int>) {
        val ordered = ids.distinct()
        val listed = ordered.toSet()
        val admitted = ordered.take(maxConcurrent).toSet()
        val liveNow = live.keys.toSet()
        val playingIds = cells.values.filter { it in liveNow }.map { it.channel }.toSet()

        // Off-screen and still holding a slot: the budget's cheapest to drop, longest grace first. The
        // fullscreen player is live on the device and occupies one, but no scroll may take it away —
        // it is counted and never in this pool.
        val evictable = cells.values
            .filter { it in liveNow && it.channel !in listed }
            .sortedBy { live.getOrDefault(it, NOT_GRACED) } // reclaimable, so it also sits in [budget]
        // Slots already gone: cells that are listed but beyond the line close the moment they hear it.
        val degrading = liveNow.count { it.channel in listed && it.channel !in admitted }
        var budget = liveNow.size - degrading
        val evictions = mutableListOf<Cell>()
        val openings = mutableListOf<Int>()
        for (id in admitted.filter { it !in playingIds }) {
            when {
                budget < maxConcurrent -> { budget++; openings += id }
                evictions.size < evictable.size -> {
                    evictions += evictable[evictions.size]
                    openings += id // the eviction hands this cell the slot it just freed
                }
                // Nothing off-screen left to evict: this visible cell degrades instead.
            }
        }
        openings.forEach { id -> live[cell(id)] = NOT_GRACED } // reserve before the open can come back

        val starting = openings.toSet()
        ordered.forEach { id ->
            val standing = if (id in admitted && (id in playingIds || id in starting)) Standing.ADMITTED else Standing.STARVED
            cell(id).send(Msg.Apply(standing))
        }
        // An eviction is two messages, in this order: the cell must know it is off-screen before the
        // slot is taken away, or it would still believe itself admitted and ignore the eviction.
        cells.values.filter { it.channel !in listed }.forEach { it.send(Msg.Apply(Standing.INVISIBLE)) }
        evictions.forEach { it.send(Msg.Evict) }
    }

    /** Hands a cell the render target it plays into; a visible cell with one opens. */
    fun attach(channel: Int, surface: Any) {
        cell(channel).send(Msg.Attach(surface))
        synchronized(lock) { fullscreen }?.takeIf { it.channel == channel }?.send(Msg.Attach(surface))
    }

    /** Moves the grid clock and asks every live handle for the same target, coalesced per handle. */
    fun seekAll(t: LocalDateTime) {
        targetClockFlow.value = t
        everyCell().forEach { it.send(Msg.RequestSeek(t)) }
    }

    /**
     * The user picked another day: every open from here on plays [next]. Nothing playing is stopped
     * or re-opened here — a seek is absolute time, so [seekAll] with the new day's stamp moves the
     * live handles across the boundary, and a handle that re-opens for any other reason (a scroll, a
     * surface coming back) picks the new day up from [openHandle].
     *
     * The grid clock goes with the old day: it was the time-of-day somebody sought *that day* to,
     * and carrying it over would start the new day's re-opens at the old day's last seek while the
     * cursor the user sees sits at the new day's midnight — so it is cleared, and [startAt] falls
     * back to [GRID_START] until a seek on the new day says where it is.
     */
    fun changeDay(next: LocalDate) {
        day = next
        targetClockFlow.value = null
    }

    fun pauseAll() = everyCell().forEach { it.send(Msg.Pause) }

    fun resumeAll() = everyCell().forEach { it.send(Msg.Resume) }

    /**
     * Sets [speed] — the vendor's own encoding — on every playing cell, like [pauseAll] does for the
     * pause state. Today the detail screen's speed button is the only caller, and the detail plays
     * one cell; the grid page offers no speed control (v1). A cell with nothing live takes no
     * message to heart: [Cell.control] drops it, exactly as a pause on a stopped cell would.
     */
    fun setSpeed(speed: Int) = everyCell().forEach { it.send(Msg.SetSpeed(speed)) }

    // ---- capture ------------------------------------------------------------
    //
    // The capture controls belong to the fullscreen detail, and so does the player they address:
    // unlike [pauseAll] these asks are one cell's, and unlike every other control they want an
    // answer — "saved" is something the screen says only once it is true.

    /**
     * Asks the fullscreen player to write the frame it is rendering into [file], answering whether
     * it did: false when nothing is fullscreen, nothing is playing, or the device refused. The file
     * is the caller's scratch space ([Captures]); the engine writes it whole itself.
     */
    suspend fun snapshot(file: Path): Boolean = capture(CaptureAsk.SNAPSHOT, file)

    /**
     * Asks the fullscreen player to start writing its stream into [file] as an mp4, until
     * [recordStop]. A player that re-opens abandons the clip — the answer says the device took the
     * ask, not that the file will ever be finished.
     */
    suspend fun recordStart(file: Path): Boolean = capture(CaptureAsk.RECORD_START, file)

    /** Closes the mp4 [recordStart] opened; the engine finishes writing the file on the way out. */
    suspend fun recordStop(): Boolean = capture(CaptureAsk.RECORD_STOP, null)

    /**
     * One capture ask, to the fullscreen cell's mailbox and back. The deferred is what makes the
     * answer travel with the ask rather than through a shared flow, and the mailbox is what makes it
     * always come: the actor processes messages one at a time, so an ask queued before a stop is
     * answered by the player before the stop that follows it ever runs — and once the cell has
     * stopped, [stopAll] has already cleared [fullscreen], so no later ask reaches a dead mailbox
     * (`aCaptureInFlightIsAnsweredBeforeTheStopBehindIt` pins both halves of that).
     */
    private suspend fun capture(ask: CaptureAsk, file: Path?): Boolean {
        val target = synchronized(lock) { fullscreen } ?: return false
        val done = CompletableDeferred<Boolean>()
        target.send(Msg.Capture(ask, file, done))
        return done.await()
    }

    /** Stops every handle there is. Each cell leaves the grid and opens afresh on the next scroll. */
    fun stopAll() = synchronized(lock) {
        (cells.values + listOfNotNull(fullscreen)).forEach { it.send(Msg.Stop) }
        cells.clear()
        fullscreen = null
        Unit
    }

    /**
     * The fullscreen path: one camera on the stream the caller chose, at [at]. It takes the device's
     * whole playback budget, so the grid players stop — they re-open on the next [setVisible] when
     * the grid comes back. The [surface] is the seam's `Any`, as in [attach].
     */
    fun open(channel: Int, at: LocalTime, surface: Any, stream: PlaybackStream) {
        stopAll()
        val player = Cell(channel)
        synchronized(lock) { fullscreen = player }
        player.send(Msg.Open(at, surface, stream))
    }

    /** A cell lives for the whole session; its actor is the only thing that ever touches its state. */
    private fun cell(id: Int): Cell = cells.computeIfAbsent(id) { Cell(it) }

    private fun everyCell(): List<Cell> = synchronized(lock) { cells.values + listOfNotNull(fullscreen) }

    private fun rememberPosition(cell: Cell, t: LocalDateTime) = synchronized(lock) {
        positions[cell] = t
        sharedPositionFlow.value = positions.values.maxOrNull()
    }

    private fun forgetPosition(cell: Cell) = synchronized(lock) {
        positions.remove(cell)
        sharedPositionFlow.value = positions.values.maxOrNull()
    }

    /** Where a cell plays from: the grid clock if the user sought somewhere, otherwise the day's start. */
    private fun startAt(): LocalTime = targetClockFlow.value?.toLocalTime() ?: GRID_START

    private enum class Standing {
        /** Visible and within the cap: must be playing. */
        ADMITTED,

        /** Visible but beyond the cap: must be stopped now — a slot it holds is one the next cell needs. */
        STARVED,

        /** Scrolled off the grid: may keep playing until the grace period passes. */
        INVISIBLE,
    }

    /** A cell the policy admitted but that cannot play yet: nothing renders into it. */
    class MissingSurface(val channel: Int) :
        IllegalStateException("cell ch$channel is admitted but has no surface to render into")

    private sealed interface Msg {
        data class Apply(val standing: Standing) : Msg
        data class Attach(val surface: Any) : Msg
        data class Open(val at: LocalTime, val surface: Any, val stream: PlaybackStream) : Msg
        data class RequestSeek(val t: LocalDateTime) : Msg

        /** The cell's coalescer has settled on a target; the actor turns it into a device seek. */
        data class Seek(val t: LocalDateTime) : Msg

        /** The handle rendered a frame at [t]. */
        data class Reported(val t: LocalDateTime) : Msg
        data object Pause : Msg
        data object Resume : Msg

        /** The playback speed the user asked for, already in the vendor's own encoding. */
        data class SetSpeed(val speed: Int) : Msg

        /** A visible cell needs this graced cell's slot; the grace period ends right here. */
        data object Evict : Msg
        data object GraceElapsed : Msg
        data object Stop : Msg

        /**
         * A capture ask: the device call to make, the scratch file to make it write (none for a
         * stop), and the deferred the asker is waiting on. The only message in this mailbox that
         * carries a reply — which the mailbox's own ordering is what guarantees: an ask is processed
         * before any stop queued behind it, and a cell that has stopped is one no ask can reach.
         */
        data class Capture(val ask: CaptureAsk, val file: Path?, val done: CompletableDeferred<Boolean>) : Msg
    }

    /** The three device calls a capture ask stands for — the [PlaybackHandle] methods, in order. */
    private enum class CaptureAsk { SNAPSHOT, RECORD_START, RECORD_STOP }

    /**
     * One camera cell. Every field here is confined to this cell's actor — the coroutine draining
     * [mailbox] — so the class carries no locks: two messages can never be processed at once.
     */
    private inner class Cell(val channel: Int) {

        val mailbox = Channel<Msg>(capacity = Channel.UNLIMITED)
        private val actor: Job = scope.launch {
            try {
                for (msg in mailbox) on(msg)
            } finally {
                // Reached by cancellation too: the scope died with a handle live, and stopping it here
                // is the only chance left — a cancellation that skips the stop is exactly the leak.
                withContext(NonCancellable) { close() }
            }
        }

        private var standing = Standing.INVISIBLE
        private var surface: Any? = null
        private var handle: PlaybackHandle? = null
        private var coalescer: SeekCoalescer? = null

        /** What [open] was last asked for, so a surface arriving late re-opens the same player. */
        private var wanted: Pair<LocalTime, PlaybackStream>? = null

        /** The coalescer worker and the handle's collectors, alive exactly as long as the handle. */
        private var session: Job? = null
        private var grace: Job? = null

        /** Mailboxes are unbounded, so sending never blocks and never suspends. */
        fun send(msg: Msg) {
            mailbox.trySend(msg)
        }

        private suspend fun on(msg: Msg) {
            when (msg) {
                is Msg.Apply -> apply(msg.standing)
                is Msg.Attach -> {
                    surface = msg.surface
                    if (standing == Standing.ADMITTED && handle == null) {
                        wanted?.let { (at, stream) -> open(at, stream) }
                    }
                }
                is Msg.Open -> {
                    standing = Standing.ADMITTED
                    surface = msg.surface
                    open(msg.at, msg.stream)
                }
                Msg.Evict ->
                    // A visible cell took this slot. An Apply that arrived first may have made this
                    // cell visible again — then the eviction is stale and the cell stays.
                    if (standing != Standing.ADMITTED) close()
                Msg.GraceElapsed ->
                    // Still queued from a grace period that was cancelled on a scroll back: ignore it.
                    if (standing != Standing.ADMITTED) close()
                is Msg.RequestSeek -> coalescer?.request(msg.t)
                is Msg.Seek -> control { it.seekTo(msg.t) }
                is Msg.Reported ->
                    // A report that queued behind a stop belongs to a handle that no longer plays; it
                    // must not raise the grid clock for a cell that is not on it.
                    if (handle != null) rememberPosition(this, msg.t)
                Msg.Pause -> control { it.pause() }
                Msg.Resume -> control { it.resume() }
                is Msg.SetSpeed -> control { it.setSpeed(msg.speed) }
                Msg.Stop -> closeForever()
                is Msg.Capture -> capture(msg)
            }
        }

        /**
         * One capture ask, answered truthfully: the device took it, or it did not. A *refusal* (the
         * `Exception` half) has no failure flow — the asker is waiting on the deferred and is the one
         * who turns it into a message, so reporting it here too would say it twice. An *Error* is
         * different: the answer cannot say what blew up (likeliest an `UnsatisfiedLinkError` — the
         * capture JNI calls are exercised for the first time on a device), so it goes to
         * [cellFailuresFlow] where every other infrastructure fault lands, and the ask is answered
         * `false` regardless — completing [Msg.Capture.done] before anything escapes is what keeps
         * the asker off a wait that would never end, with its buttons stuck down and this cell (still
         * [GridCoordinator.fullscreen]) the capture target no ask could ever get an answer out of.
         */
        private suspend fun capture(msg: Msg.Capture) {
            val target = handle ?: run {
                msg.done.complete(false) // the player this ask was addressed to is already gone
                return
            }
            msg.done.complete(
                try {
                    when (msg.ask) {
                        CaptureAsk.SNAPSHOT -> target.snapshotTo(msg.file.toString())
                        CaptureAsk.RECORD_START -> target.recordStartTo(msg.file.toString())
                        CaptureAsk.RECORD_STOP -> target.recordStop()
                    }
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled // the caller's own giving-up is not a refusal
                } catch (failure: Exception) {
                    false // the vendor refused it, or the bridge blew up underneath it
                } catch (failure: Throwable) {
                    cellFailuresFlow.tryEmit(failure)
                    false // an Error is not the vendor's refusal, but it is still no capture
                },
            )
        }

        /**
         * One control on the live handle. A device that refuses it must not kill the actor — the
         * actor is what stands between this handle and a leak — so the refusal is reported and the
         * cell carries on, exactly as a refused open or stop does. Any fault counts: the vendor's
         * negative return, a bridge blowing up underneath it, our own bug in the call path.
         */
        private suspend fun control(call: suspend (PlaybackHandle) -> Unit) {
            val target = handle ?: return
            try {
                call(target)
            } catch (cancelled: CancellationException) {
                throw cancelled // the caller giving up is not the device's fault
            } catch (failure: Exception) {
                cellFailuresFlow.tryEmit(failure)
            }
        }

        private suspend fun apply(next: Standing) {
            cancelGrace()
            standing = next
            when (next) {
                Standing.ADMITTED -> if (handle == null) open(startAt(), PlaybackStream.SUB)
                Standing.STARVED -> close()
                Standing.INVISIBLE -> if (handle == null) {
                    // Demoted before it ever opened: the slot the plan reserved is nobody's now,
                    // so hand it back — an uncontended scroll-off would strand it in the ledger.
                    live.remove(this)
                } else {
                    armGrace()
                }
            }
        }

        private suspend fun open(at: LocalTime, stream: PlaybackStream) {
            wanted = at to stream
            val renderInto = surface ?: surfaceFor(channel) ?: run {
                // Admitted with nothing to play into: not an error, but the UI has to know the cell
                // is stuck, because nothing else will tell it. It keeps the slot it was granted — it
                // is the user's visible cell — and plays the moment a surface arrives.
                cellFailuresFlow.tryEmit(MissingSurface(channel))
                return
            }
            val session = SupervisorJob(scope.coroutineContext[Job])
            this.session = session
            // Everything the handle needs coalesced or collected dies with it, not with the grid.
            val cellScope = CoroutineScope(scope.coroutineContext + session)
            val coalescer = SeekCoalescer(scope = cellScope)
            this.coalescer = coalescer
            val started = try {
                withContext(ioDispatcher) { openHandle(channel, day, at, renderInto, stream) }
            } catch (failure: Throwable) {
                // The cell stays closed, gives its slot back, and reports why; the next Apply retries.
                session.cancel()
                this.session = null
                this.coalescer = null
                live.remove(this)
                cellFailuresFlow.tryEmit(failure)
                return
            }
            handle = started
            live[this] = NOT_GRACED // already reserved by the plan that granted this open, if it did
            cellScope.launch { coalescer.due.collect { mailbox.trySend(Msg.Seek(it)) } }
            cellScope.launch {
                started.devicePosition.collect { t -> t?.let { mailbox.trySend(Msg.Reported(it)) } }
            }
        }

        private fun armGrace() {
            if (handle == null) return
            live[this] = graceIssued.incrementAndGet() // when the slot is wanted, this one goes first
            grace = scope.launch {
                delay(gracePeriod)
                mailbox.trySend(Msg.GraceElapsed)
            }
        }

        private fun cancelGrace() {
            grace?.cancel()
            grace = null
            if (handle != null) live[this] = NOT_GRACED
        }

        /**
         * Stops this cell's handle. The handle is forgotten — and its slot given back — before the
         * stop is awaited, so a control queued behind it finds nothing to address. This is the one
         * [PlaybackHandle.stop] that pairs the open: a handle dropped without it would leak the
         * vendor's listener. Also the teardown of a cancelled scope, from the actor's `finally`.
         */
        private suspend fun close() {
            cancelGrace()
            val dying = handle
            handle = null
            coalescer = null
            live.remove(this) // this cell's slot only — never a successor on the same channel
            forgetPosition(this)
            try {
                dying?.stop()
            } catch (cancelled: CancellationException) {
                throw cancelled // NonCancellable above still lets the caller's own cancellation through
            } catch (failure: Exception) {
                // The vendor refused the stop — or the bridge exploded — but the handle releases its
                // listener regardless, and a retry would be a no-op on the handle's own guard. One
                // cell's stop must not kill the actor that serves the rest of the grid.
                cellFailuresFlow.tryEmit(failure)
            }
            // Now the handle's helpers. Cancelling them after the stop — rather than before — means a
            // report that was already on its way still lands in this mailbox, where the Reported
            // guard drops it, instead of vanishing mid-flight.
            session?.cancel()
            session = null
        }

        /** [Msg.Stop]: this cell is leaving the grid for good, so its actor ends with it. */
        private suspend fun closeForever() {
            close()
            mailbox.close()
            actor.cancel()
        }
    }

    private companion object {
        /**
         * A cell with no seek behind it plays the day from midnight. Where a day *starts* is the
         * caller's product decision — the calendar strip's day tap lands its first recorded minute
         * with a [seekAll][com.xmeye.client.ui.playback.PlaybackViewModel.selectDay] once the day's
         * map is in, and until then an unsought day plays from its first second.
         */
        val GRID_START: LocalTime = LocalTime.MIDNIGHT

        /** A live handle that is not in its grace period, and so never the one a slot is taken from. */
        const val NOT_GRACED = Long.MAX_VALUE
    }
}
