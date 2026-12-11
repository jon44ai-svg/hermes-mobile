package com.m57.hermescontrol.ui.chat.edit

/**
 * Legacy route: the rewind *is* the submit. `prompt.submit` carries `truncate_before_row_id` with
 * `confirm_truncate`, so one frame both takes the tail back and starts the new turn.
 */
class TruncatingRewindPrompt(
    private val transport: RewindTransport,
    private val acks: RewindAcks,
) : RewindPrompt {
    override suspend fun submit(request: RewindRequest): RewindSubmit {
        val requestId =
            transport.sendRewindPrompt(
                sessionId = request.sessionId,
                text = request.text,
                targetRowId = request.rowId,
                emptyCut = request.emptyCut,
                onSent = acks::open,
            )
        acks.open(requestId)
        return acks.await(requestId).toSubmit()
    }
}

/** Maps the bridge's answer, where null means "the gateway never said". */
internal fun RewindAck?.toSubmit(): RewindSubmit =
    when {
        this == null -> RewindSubmit.Unanswered
        accepted -> RewindSubmit.Accepted(userRowId)
        else -> RewindSubmit.Refused(notice)
    }
