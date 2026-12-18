package com.xmeye.client.domain

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher

/**
 * A stand-in for `Dispatchers.IO` that runs its work inline — the way the unconfined test dispatchers
 * the rest of this suite injects do — except the one dispatch armed by [holdNext], which parks until
 * [release] runs it. It stands in for the io step that is *still out* while the main thread goes on:
 * the grid open a day change races, or the disk sweep a new day's frame asks against. Virtual time
 * cannot produce that ordering on its own, because one test scheduler drains everything due now.
 */
internal class HoldOneDispatcher : CoroutineDispatcher() {

    private val held = ArrayDeque<Runnable>()

    @Volatile private var holding = false

    /** Arms the trap: the next dispatch parks instead of running. */
    fun holdNext() {
        holding = true
    }

    /** Runs everything parked, in arrival order; dispatches from here on run inline again. */
    fun release() {
        holding = false
        while (true) held.removeFirstOrNull()?.run() ?: return
    }

    /** How much is parked — a precondition, not a behaviour: the tests assert on what it made happen. */
    val parkedCount: Int get() = held.size

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (holding) {
            holding = false // one trap, one catch: everything after runs inline again
            held.addLast(block)
            return
        }
        block.run()
    }
}
