package com.m57.hermescontrol.ui.chat.edit

/**
 * Session-authority route: the rewind and the new turn are two writes. `session.mutate` with
 * `operation = "rewind"` archives the tail under a generation fence; the plain submit that follows is
 * what the agent answers. A refused mutation stops the sequence — the prompt is never sent, so a
 * refusal cannot leave the session with a cut transcript and no new turn.
 */
class AuthorityRewindPrompt(
    private val transport: RewindTransport,
    private val acks: RewindAcks,
) : RewindPrompt {
    override suspend fun submit(request: RewindRequest): RewindSubmit {
        val rewindId = transport.sendRewind(request.sessionId, request.rowId, onSent = acks::open)
        acks.open(rewindId)
        when (val rewind = acks.await(rewindId).toSubmit()) {
            is RewindSubmit.Refused -> return rewind
            RewindSubmit.Unanswered -> return RewindSubmit.Unanswered
            is RewindSubmit.Accepted -> Unit
        }
        // The plain submit is what writes the replacement row; bind it to the anchor exactly.
        val submitId = transport.sendPrompt(request.sessionId, request.text, request.anchorId, onSent = acks::open)
        acks.open(submitId)
        return acks.await(submitId).toSubmit()
    }
}
