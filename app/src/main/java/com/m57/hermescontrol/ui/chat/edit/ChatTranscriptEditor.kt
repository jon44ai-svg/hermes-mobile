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
)

internal fun planCut(
    anchorId: String,
    newText: String,
    messages: List<ChatMessage>,
): CutPlan? {
    val index = messages.indexOfFirst { it.id == anchorId }
    if (index < 0) return null
    val kept = messages.take(index) + messages[index].copy(content = newText)
    return CutPlan(kept = kept, dropped = messages.drop(index + 1))
}

/**
 * Applies a [CutPlan] to the client: the canonical history swap replaces persisted rows the same way
 * the compaction path does, then the in-memory list is trimmed so UI, Room and the gateway agree.
 */
class ChatTranscriptEditor(
    private val repo: com.m57.hermescontrol.ui.chat.ChatPersistenceRepository,
    private val ioDispatcher: CoroutineDispatcher,
    /** Applies the cut to the UI state: `(anchorId, newText, droppedIds)`. */
    private val applyCut: (anchorId: String, newText: String, droppedIds: List<String>) -> Unit,
) {
    /** Returns how many messages were removed after [anchor]. */
    suspend fun replaceFrom(
        anchor: ChatMessage,
        newText: String,
        messages: List<ChatMessage>,
        sessionId: String,
    ): Int {
        val plan = planCut(anchor.id, newText, messages) ?: return 0
        kotlinx.coroutines.withContext(ioDispatcher) {
            repo.replaceCanonicalHistory(sessionId, plan.kept)
        }
        applyCut(anchor.id, newText, plan.dropped.map { it.id })
        return plan.dropped.size
    }
}
