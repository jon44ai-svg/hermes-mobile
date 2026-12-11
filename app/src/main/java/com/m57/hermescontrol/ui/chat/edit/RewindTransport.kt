package com.m57.hermescontrol.ui.chat.edit

/**
 * The wire as the rewind needs it: two writes and one question. Implemented by the chat view model
 * over `HermesWsClient`, so the edit path depends on four functions rather than on a socket.
 */
interface RewindTransport {
    /** True when the gateway serves the canonical `session.mutate` route. */
    val sessionAuthority: Boolean

    /** Whether a rewind can be prepared now (the authority needs a known revision to fence). */
    fun canRewind(sessionId: String): Boolean

    /** `session.mutate{operation:"rewind"}`. Returns the request id. */
    fun sendRewind(
        sessionId: String,
        targetRowId: Long,
        onSent: ((String) -> Unit)? = null,
    ): String

    /** Legacy route: `prompt.submit` carrying the truncation and the replacement text. */
    fun sendRewindPrompt(
        sessionId: String,
        text: String,
        targetRowId: Long,
        emptyCut: Boolean,
        onSent: ((String) -> Unit)? = null,
    ): String

    /**
     * A plain prompt, sent after an applied rewind on the authority route. [submissionId] binds the
     * row it writes to the local bubble, so the replacement stays addressable for the next edit.
     */
    fun sendPrompt(
        sessionId: String,
        text: String,
        submissionId: String? = null,
        onSent: ((String) -> Unit)? = null,
    ): String

    /** Stops the live turn. The rewrite needs an idle session; the caller waits for it. */
    fun interrupt(sessionId: String)
}

/** Rewrites a turn and re-runs the agent. One implementation per transport model. */
interface RewindPrompt {
    suspend fun submit(request: RewindRequest): RewindSubmit
}
