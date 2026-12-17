package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.data.ws.JsonRpcError
import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.MessageRole
import com.m57.hermescontrol.ui.chat.positiveRowId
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
    /** Receipts whose row id has not reached the bubble yet, so the action is still resolvable. */
    val pendingSendIds: Set<String> = emptySet(),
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
 *
 * A just-sent bubble may not carry a row id yet (a session-authority gateway answers `prompt.submit`
 * with a submission id, not a row id). [resolveRowId] asks the host for that exact row before the
 * turn is stopped, so an unresolvable message refuses cleanly instead of interrupting the reply.
 */
class ChatMessageEditDelegate(
    private val transport: RewindTransport,
    private val transcript: ChatTranscriptEditor,
    private val snapshot: () -> EditSnapshot,
    private val notice: (EditNotice) -> String,
    /** How long a stopped turn may take to settle, and how often to look. Injectable for tests. */
    private val settleTimeoutMs: Long = 8_000L,
    private val settlePollMs: Long = 150L,
    /**
     * Resolves a durable row id from the host when the bubble does not have one yet. The second
     * argument asks for the row a just-accepted rewrite wrote, which must not reuse the old id.
     */
    private val resolveRowId: suspend (ChatMessage, Boolean) -> Long? = { anchor, replacement ->
        if (replacement) null else anchor.durableRowId()
    },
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
        val replacement = positiveRowId(map?.get("user_row_id"))
        return acks.complete(requestId, RewindAck(accepted, reason, replacement))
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
        if (state.runtimeSessionId == null) return false
        // A user turn is offered the action whether or not its row id has reached the bubble yet:
        // the row is resolved on commit (durable id, submission id, or a page read). Keying this on a
        // transient receipt is what made the pencil appear for a second after sending and vanish.
        return anchor.role == MessageRole.USER && anchor.displayKind == null
    }

    suspend fun edit(
        anchor: ChatMessage,
        text: String,
    ): EditOutcome {
        val state = snapshot()
        val sessionId = state.runtimeSessionId ?: return EditOutcome.Unavailable(notice(EditNotice.NoSession))
        if (text.isBlank()) return EditOutcome.Unavailable(notice(EditNotice.BlankText))
        if (!transport.canRewind(sessionId)) return EditOutcome.Unavailable(notice(EditNotice.Unsupported))
        // The bubble may have been reconciled since the sheet opened; always act on the current copy.
        val live = findLiveRow(state.messages, anchor) ?: anchor
        val rowId =
            live.durableRowId() ?: resolveRowId(live, false)
                ?: return EditOutcome.Unavailable(notice(EditNotice.NotSaved))
        if (!awaitIdle(sessionId)) return EditOutcome.Unavailable(notice(EditNotice.Busy))
        // Re-read after the stop: the turn that was running may have appended rows.
        val messages = snapshot().messages
        val settled = findLiveRow(messages, live) ?: live
        val request =
            RewindRequest(
                sessionId = sessionId,
                anchorId = settled.id,
                rowId = settled.durableRowId() ?: rowId,
                text = text,
                emptyCut = messages.takeWhile { it.id != settled.id }.none { it.role == settled.role },
            )
        val prompt = if (transport.sessionAuthority) authorityPrompt else legacyPrompt
        return when (val submitted = prompt.submit(request)) {
            is RewindSubmit.Accepted -> {
                // The rewrite writes a new row; keep the anchor bound to it, or clear the old id so
                // the next edit cannot target the archived one.
                val replacement = submitted.userRowId ?: resolveRowId(settled, true)
                transcript.replaceFrom(settled, text, messages, state.sessionId ?: sessionId, replacement)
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

    private companion object {
        /** Statuses a gateway answers for an admitted turn (mirrors the send path). */
        val ACCEPTED_STATUSES = setOf("streaming", "queued", "redirected", "steered", "applied", "ok")

        /** The refusal fields a gateway may fill; the first present one is the sentence shown. */
        val NOTICE_KEYS = listOf("message", "detail", "reason")
    }
}
