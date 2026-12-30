package com.gphoto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/** A semaphore that serves the most recent waiter first. */
internal class LatestFirstGate(permits: Int) {
    private val lock = Any()
    private val waiting = ArrayDeque<CompletableDeferred<Unit>>()
    private var free = permits
    val available get() = synchronized(lock) { free }

    suspend fun <T> withPermit(block: suspend () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private suspend fun acquire() {
        val turn = synchronized(lock) {
            if (free > 0) {
                free--
                return
            }
            CompletableDeferred<Unit>().also(waiting::addLast)
        }
        try {
            turn.await()
        } catch (cancelled: CancellationException) {
            // The permit may have been handed over at the same moment.
            if (!synchronized(lock) { waiting.remove(turn) }) release()
            throw cancelled
        }
    }

    private fun release() {
        val next = synchronized(lock) {
            waiting.removeLastOrNull().also { if (it == null) free++ }
        }
        next?.complete(Unit)
    }
}
