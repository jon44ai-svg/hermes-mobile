package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.data.model.SessionMessage
import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.canonicalRestId
import kotlinx.coroutines.delay

/** The REST role of a real user turn (display-only markers also ride as user rows). */
private const val USER_ROLE = "user"

/**
 * The durable gateway row id an edit targets: the receipt's id, or the one encoded in the canonical
 * `rest-<session>-<row>` id. A message that has neither is not addressable yet.
 */
internal fun ChatMessage.durableRowId(): Long? = serverRowId ?: canonicalRestId?.substringAfterLast('-')?.toLongOrNull()

/**
 * The live copy of [anchor]. The transcript merge keeps the local id and aliases the server identity
 * onto that row, but a sheet may have opened before it did, so match the row the merge produced too:
 * by the sender's submission id (the authority persists it) and by the canonical REST id.
 */
internal fun findLiveRow(
    messages: List<ChatMessage>,
    anchor: ChatMessage,
): ChatMessage? {
    val restId = anchor.canonicalRestId
    return messages.firstOrNull {
        it.id == anchor.id ||
            (anchor.id.isNotBlank() && it.submissionId == anchor.id) ||
            (restId != null && it.canonicalRestId == restId)
    }
}

/**
 * The exact user row the gateway wrote for [submissionId]. Session-authority gateways persist the
 * client's submission id on the stored row instead of returning `user_row_id`, so this is the one
 * non-inferential bridge from a local bubble to its row. Display-only markers also ride as user rows;
 * they are not turns and are never a rewind target.
 */
internal fun findSubmissionRow(
    page: List<SessionMessage>,
    submissionId: String,
): Long? {
    if (submissionId.isBlank()) return null
    // A rewrite keeps the same submission id on the replacement it writes, and the archived row it
    // replaced may still be visible to an `include_compacted` read. Row ids are monotonic, so the
    // newest match is the row that is live now.
    return page
        .filter {
            it.role?.lowercase() == USER_ROLE &&
                it.display_kind == null &&
                it.submissionId == submissionId
        }.mapNotNull { it.id?.takeIf { id -> id > 0 }?.toLong() }
        .maxOrNull()
}

/**
 * Last-resort address for gateways that neither return `user_row_id` nor persist a submission id:
 * the newest active user row whose text equals the bubble's. Row ids are monotonic, so a rewrite's
 * replacement wins over the archived row it replaced, and display-only markers never match.
 */
internal fun findContentRow(
    page: List<SessionMessage>,
    content: String,
): Long? {
    val wanted = content.trim()
    if (wanted.isEmpty()) return null
    return page
        .asSequence()
        .filter { it.role?.lowercase() == USER_ROLE && it.display_kind == null }
        .filter { (it.displayContentText ?: it.contentText).trim() == wanted }
        .mapNotNull { it.id?.takeIf { id -> id > 0 }?.toLong() }
        .maxOrNull()
}

/**
 * Resolves the row an edit needs without touching the live transcript.
 *
 * A just-sent bubble can be addressable through three exact identities: a known row id, the receipt
 * the send store holds, or the submission id the gateway persisted. The first two are local; the last
 * needs one read of the newest page, so a failed lookup is retried for a bounded window instead of
 * trusting text or position. Nothing here merges history — the streaming path stays untouched.
 */
internal class EditRowResolver(
    private val currentMessages: () -> List<ChatMessage>,
    private val fetchLatestPage: suspend () -> List<SessionMessage>?,
    private val bind: (messageId: String, rowId: Long) -> Unit,
    private val attempts: Int = 4,
    private val pollMs: Long = 300L,
) {
    /**
     * The durable row id for [anchor], or null when it is not visible yet. [forceLookup] is for the
     * row a just-accepted rewrite wrote: the anchor still carries the id of the row it replaced, so
     * the known-id shortcuts must be skipped.
     */
    suspend fun resolve(
        anchor: ChatMessage,
        forceLookup: Boolean = false,
    ): Long? {
        if (!forceLookup) {
            anchor.durableRowId()?.let { return it }
            findLiveRow(currentMessages(), anchor)?.durableRowId()?.let { return it }
        }
        repeat(attempts) { attempt ->
            if (attempt > 0 && pollMs > 0L) delay(pollMs)
            val page = fetchLatestPage() ?: return@repeat
            val rowId =
                findSubmissionRow(page, anchor.id)
                    ?: anchor.submissionId?.let { findSubmissionRow(page, it) }
                    ?: findContentRow(page, anchor.content)
                    ?: return@repeat
            bind(anchor.id, rowId)
            return rowId
        }
        return null
    }
}
