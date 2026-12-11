package com.m57.hermescontrol.ui.chat.edit

/**
 * A committed rewrite: [text] replaces the user row [rowId] and every row after it, then the agent
 * runs from there. [rowId] is the durable gateway row id, which is what both transports fence on.
 */
data class RewindRequest(
    val sessionId: String,
    val rowId: Long,
    val text: String,
    /** True when the cut leaves no user turn before it, which the gateway admits only with consent. */
    val emptyCut: Boolean,
)

/** What the gateway answered about one request id. */
data class RewindAck(
    val accepted: Boolean,
    val notice: String?,
)

/** The outcome of handing a [RewindRequest] to the wire. */
sealed interface RewindSubmit {
    data object Accepted : RewindSubmit

    /** The gateway refused. Nothing was written; [notice] is its own sentence when it gave one. */
    data class Refused(
        val notice: String?,
    ) : RewindSubmit

    /** No answer in time. The edit may or may not have landed, so the caller must not cut. */
    data object Unanswered : RewindSubmit
}
