package com.m57.hermescontrol.ui.chat.edit

/**
 * A committed rewrite: [text] replaces the user row [rowId] and every row after it, then the agent
 * runs from there. [rowId] is the durable gateway row id, which is what both transports fence on.
 * [anchorId] is the local bubble id: the authority route carries it as the replacement turn's
 * `submission_id`, so the new row stays exactly bound to the row the user is looking at.
 */
data class RewindRequest(
    val sessionId: String,
    val anchorId: String,
    val rowId: Long,
    val text: String,
    /** True when the cut leaves no user turn before it, which the gateway admits only with consent. */
    val emptyCut: Boolean,
)

/** What the gateway answered about one request id. [userRowId] is the row a rewrite wrote, if it said. */
data class RewindAck(
    val accepted: Boolean,
    val notice: String?,
    val userRowId: Long? = null,
)

/** The outcome of handing a [RewindRequest] to the wire. */
sealed interface RewindSubmit {
    /** The gateway accepted. The replacement user row, when the transport named it. */
    data class Accepted(
        val userRowId: Long? = null,
    ) : RewindSubmit

    /** The gateway refused. Nothing was written; [notice] is its own sentence when it gave one. */
    data class Refused(
        val notice: String?,
    ) : RewindSubmit

    /** No answer in time. The edit may or may not have landed, so the caller must not cut. */
    data object Unanswered : RewindSubmit
}
