package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.ui.chat.ChatMessage
import kotlinx.coroutines.CoroutineDispatcher

/**
 * What a rewrite leaves behind: the prefix, then the anchor with its new text. Everything after the
 * anchor is dropped. Pure, so the boundary is tested rather than assumed — an off-by-one here would
 * delete the message the user edited, or keep the reply they are trying to replace.
 */
internal data class CutPlan(
    val kept: List<ChatMessage>,
    val dropped: List<ChatMessage>,
    /** The anchor as it should be rendered and persisted after the rewrite. */
    val anchor: ChatMessage,
)

/**
 * [replacementRowId] is the row the gateway wrote for the new text. The anchor of a rewrite is a new
 * row server-side, so keeping the old id would target an archived row on the next edit. When the
 * transport did not name it, the old identity is cleared and [ChatMessage.id] stays the key the
 * submission-id lookup can resolve.
 */
internal fun planCut(
    anchorId: String,
    newText: String,
    messages: List<ChatMessage>,
    replacementRowId: Long? = null,
): CutPlan? {
    val index = messages.indexOfFirst { it.id == anchorId }
    if (index < 0) return null
    val anchor = messages[index]
    // The canonical id the anchor carried points at the row the gateway just archived, so it must not
    // survive the cut: the replacement row is re-identified by its id (or submission id) instead.
    val rewritten =
        anchor.copy(
            content = newText,
            serverRowId = replacementRowId,
            restId = null,
            submissionId = if (replacementRowId == null) anchor.id else anchor.submissionId,
        )
    return CutPlan(kept = messages.take(index) + rewritten, dropped = messages.drop(index + 1), anchor = rewritten)
}

/**
 * Applies a [CutPlan] to the client: the canonical history swap replaces persisted rows the same way
 * the compaction path does, then the in-memory list is trimmed so UI, Room and the gateway agree.
 */
class ChatTranscriptEditor(
    private val repo: com.m57.hermescontrol.ui.chat.ChatPersistenceRepository,
    private val ioDispatcher: CoroutineDispatcher,
    /** Applies the cut to the UI state: `(rewritten anchor, dropped ids)`. */
    private val applyCut: (anchor: ChatMessage, droppedIds: List<String>) -> Unit,
) {
    /** Returns how many messages were removed after [anchor]. */
    suspend fun replaceFrom(
        anchor: ChatMessage,
        newText: String,
        messages: List<ChatMessage>,
        sessionId: String,
        replacementRowId: Long? = null,
    ): Int {
        val plan = planCut(anchor.id, newText, messages, replacementRowId) ?: return 0
        kotlinx.coroutines.withContext(ioDispatcher) {
            repo.replaceCanonicalHistory(sessionId, plan.kept)
        }
        applyCut(plan.anchor, plan.dropped.map { it.id })
        return plan.dropped.size
    }
}
