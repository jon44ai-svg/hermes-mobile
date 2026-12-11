package com.m57.hermescontrol.plugin

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * A per-user-message action contributed by a plugin.
 *
 * The host renders [icon] in the user bubble's action row and opens [content] in a bottom sheet when
 * it is tapped. The host owns every dangerous operation: [PluginChatActionScope.rewindAndResend]
 * replaces the message, and everything after it, with new text and re-runs the agent. A plugin never
 * reaches the socket, the chat view model or the transcript store.
 *
 * [id] must match [PluginRegistry.ID_PATTERN] and be unique within the plugin.
 */
class PluginChatAction(
    val id: String,
    val icon: ImageVector,
    /**
     * The action's name, read inside composition so a built-in plugin can localize it with
     * `stringResource`. The host falls back to a generic label when this returns a blank string.
     */
    val label: @Composable () -> String,
    /** Whether the action applies to a message. The host hides the action when this is false. */
    val appliesTo: (PluginChatMessage) -> Boolean,
    val content: @Composable (PluginChatActionScope) -> Unit,
)

/**
 * A user message as a plugin sees it: primitives only, so the plugin API does not leak the chat
 * screen's model. The host decides what is *possible* ([canEdit]); the plugin decides what is
 * *useful* ([PluginChatAction.appliesTo]).
 */
class PluginChatMessage(
    /**
     * Durable gateway row id, when the transcript already knows it. Null means "not reconciled yet",
     * not "not editable": the host resolves the id on commit, and [canEdit] is the authority on
     * whether a rewrite is possible right now.
     */
    val rowId: Long?,
    val text: String,
    /** Display-only row kinds (tool cards, notices). Null for a real user turn. */
    val displayKind: String?,
    val hasAttachments: Boolean,
    /** False while the transcript is showing a historical slice rather than the live session. */
    val isLiveTranscript: Boolean,
    /** Host policy: the session, transport and profile lock all allow a rewind right now. */
    val canEdit: Boolean,
)

/** What a rewind removes. Counted by the host so the plugin can state the cost before committing. */
data class PluginRewindImpact(
    val removedMessages: Int,
    val removedTurns: Int,
    val toolCalls: Int,
    /** True when a reply is still running and committing will stop it. */
    val stopsRunningTurn: Boolean = false,
)

/** What a plugin may do with the message it was opened for. */
class PluginChatActionScope(
    val message: PluginChatMessage,
    val impact: PluginRewindImpact,
    /** Closes the host sheet. */
    val close: () -> Unit,
    /**
     * Replaces [message] and every message after it with [text], then re-runs the agent from there.
     * Cancelling the caller's coroutine does not abort the request; the outcome is reported exactly
     * once, and a refusal leaves the transcript untouched.
     */
    val rewindAndResend: suspend (text: String) -> PluginRewindOutcome,
)

/** The result of [PluginChatActionScope.rewindAndResend]. */
sealed interface PluginRewindOutcome {
    /** The gateway accepted the edit and the agent is running from the new text. */
    data object Sent : PluginRewindOutcome

    /** The gateway refused. Nothing changed locally; [notice] is a sentence to show the user. */
    data class Refused(
        val notice: String,
    ) : PluginRewindOutcome

    /** The edit could not be attempted at all (no session, no connection, unsupported gateway). */
    data class Unavailable(
        val notice: String,
    ) : PluginRewindOutcome
}
