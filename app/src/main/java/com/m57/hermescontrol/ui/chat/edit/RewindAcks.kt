package com.m57.hermescontrol.ui.chat.edit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns the chat view model's request callbacks into suspending answers.
 *
 * A rewind is fire-and-forget on the wire: the ack arrives later, by request id, from the socket
 * reader. This is the only bridge between the two, so a transport implementation can `submit` and
 * wait without owning any socket state. An unanswered request is not a refusal: [await] reports it
 * as unproven so the caller can leave the transcript alone.
 */
class RewindAcks {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<RewindAck>>()

    /** The deferred for [requestId], created on first use so an early answer is never lost. */
    private fun deferredFor(requestId: String): CompletableDeferred<RewindAck> =
        pending.computeIfAbsent(requestId) { CompletableDeferred() }

    /** Registers [requestId] before the frame can be answered, so an early ack is never dropped. */
    fun open(requestId: String) {
        deferredFor(requestId)
    }

    /** Whether [requestId] is a rewind this bridge is waiting on. */
    fun handles(requestId: String): Boolean = pending.containsKey(requestId)

    /** Delivers an answer. Unknown ids are ignored: they belong to another subsystem. */
    fun complete(
        requestId: String,
        ack: RewindAck,
    ): Boolean {
        // The entry stays until the sender's await consumes it, so an answer that lands first is
        // still waiting there instead of being dropped.
        val deferred = pending[requestId] ?: return false
        deferred.complete(ack)
        return true
    }

    /**
     * Waits for the answer to [requestId]. Null means the gateway never answered in time, which is
     * distinct from a refusal: the caller must not assume the edit was applied.
     */
    suspend fun await(requestId: String): RewindAck? {
        val deferred = deferredFor(requestId)
        return try {
            withTimeoutOrNull(TIMEOUT_MS) { deferred.await() }
        } finally {
            pending.remove(requestId)
        }
    }

    private companion object {
        /** Long enough for a slow gateway round trip, short enough that the sheet never hangs. */
        const val TIMEOUT_MS = 20_000L
    }
}
