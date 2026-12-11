package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.data.ws.JsonRpcError
import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.canonicalRestId
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Why an edit could not be attempted. The strings live in the host, so the delegate stays pure. */
enum class EditNotice {
    NotSaved,
    NoSession,
    BlankText,
    Busy,
    Unsupported,
    NoAnswer,
}

/** What the delegate needs from the chat screen, read at call time rather than held. */
data class EditSnapshot(
    val sessionId: String?,
    val runtimeSessionId: String?,
    val messages: List<ChatMessage>,
    val busy: Boolean,
)

/** The result of an edit, as the sheet sees it. */
sealed interface EditOutcome {
    data object Sent : EditOutcome

    data class Refused(
        val notice: String,
    ) : EditOutcome

    data class Unavailable(
        val notice: String,
    ) : EditOutcome
}

/**
 * Runs one edit: guard, rewind through the route's [RewindPrompt], then cut the local transcript.
 *
 * It owns no UI and no socket: the transport and the transcript are injected, and the ack for a
 * rewind comes back through [completeRequest] / [failRequest] from the view model's request
 * callbacks. That is the whole seam — everything else here is policy the sheet can state in words.
 */
class ChatMessageEditDelegate(
    private val transport: RewindTransport,
    private val transcript: ChatTranscriptEditor,
    private val snapshot: () -> EditSnapshot,
    private val notice: (EditNotice) -> String,
    /** How long a stopped turn may take to settle, and how often to look. Injectable for tests. */
    private val settleTimeoutMs: Long = 8_000L,
    private val settlePollMs: Long = 150L,
) {
    private val acks = RewindAcks()
    private val legacyPrompt = TruncatingRewindPrompt(transport, acks)
    private val authorityPrompt = AuthorityRewindPrompt(transport, acks)

    /** Whether [requestId] is a rewind this delegate is waiting on. */
    fun handles(requestId: String): Boolean = acks.handles(requestId)

    /** Routes a rewind's result. True when the id belonged to an edit. */
    fun completeRequest(
        requestId: String,
        result: Any?,
    ): Boolean {
        if (!acks.handles(requestId)) return false
        val map = result as? Map<*, *>
        // A mutation receipt carries no status: an applied edit is proven by its revision.
        val status = (map?.get("status") as? String)?.lowercase()
        val accepted = status == null || status in ACCEPTED_STATUSES
        val reason = NOTICE_KEYS.firstNotNullOfOrNull { map?.get(it) as? String }
        return acks.complete(requestId, RewindAck(accepted, reason))
    }

    /** Routes a rewind's error. True when the id belonged to an edit. */
    fun failRequest(
        requestId: String,
        error: Any?,
    ): Boolean {
        if (!acks.handles(requestId)) return false
        val reason =
            (error as? JsonRpcError)?.message
                ?: (error as? Map<*, *>)?.get("message") as? String
        return acks.complete(requestId, RewindAck(false, reason))
    }

    /** Whether the bubble should offer the action at all, before any plugin predicate runs. */
    fun canEdit(anchor: ChatMessage): Boolean {
        val state = snapshot()
        return state.runtimeSessionId != null && rowIdOf(anchor) != null
    }

    suspend fun edit(
        anchor: ChatMessage,
        text: String,
    ): EditOutcome {
        val state = snapshot()
        val sessionId = state.runtimeSessionId ?: return EditOutcome.Unavailable(notice(EditNotice.NoSession))
        if (text.isBlank()) return EditOutcome.Unavailable(notice(EditNotice.BlankText))
        val rowId = rowIdOf(anchor) ?: return EditOutcome.Unavailable(notice(EditNotice.NotSaved))
        if (!transport.canRewind(sessionId)) return EditOutcome.Unavailable(notice(EditNotice.Unsupported))
        if (!awaitIdle(sessionId)) return EditOutcome.Unavailable(notice(EditNotice.Busy))
        // Re-read after the stop: the turn that was running may have appended rows.
        val messages = snapshot().messages
        val request =
            RewindRequest(
                sessionId = sessionId,
                rowId = rowId,
                text = text,
                emptyCut = messages.takeWhile { it.id != anchor.id }.none { it.role == anchor.role },
            )
        val prompt = if (transport.sessionAuthority) authorityPrompt else legacyPrompt
        return when (val submitted = prompt.submit(request)) {
            RewindSubmit.Accepted -> {
                // The gateway has already archived the tail; mirror that locally.
                transcript.replaceFrom(anchor, text, messages, state.sessionId ?: sessionId)
                EditOutcome.Sent
            }

            is RewindSubmit.Refused -> {
                EditOutcome.Refused(submitted.notice ?: notice(EditNotice.NoAnswer))
            }

            RewindSubmit.Unanswered -> {
                EditOutcome.Unavailable(notice(EditNotice.NoAnswer))
            }
        }
    }

    /**
     * A truncating submit is refused while a turn runs (4009), so a rewrite stops the turn first and
     * waits for the session to settle. False means it would not stop in time; nothing was sent and the
     * transcript is untouched.
     */
    private suspend fun awaitIdle(sessionId: String): Boolean {
        if (!snapshot().busy) return true
        transport.interrupt(sessionId)
        return withTimeoutOrNull(settleTimeoutMs) {
            while (snapshot().busy) delay(settlePollMs)
            true
        } ?: false
    }

    /** The durable row id: the receipt's, or the one encoded in the canonical REST id. */
    private fun rowIdOf(anchor: ChatMessage): Long? =
        anchor.serverRowId ?: anchor.canonicalRestId?.substringAfterLast('-')?.toLongOrNull()

    private companion object {
        /** Statuses a gateway answers for an admitted turn (mirrors the send path). */
        val ACCEPTED_STATUSES = setOf("streaming", "queued", "redirected", "steered", "applied", "ok")

        /** The refusal fields a gateway may fill; the first present one is the sentence shown. */
        val NOTICE_KEYS = listOf("message", "detail", "reason")
    }
}
