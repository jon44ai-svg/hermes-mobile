package com.m57.hermescontrol.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.m57.hermescontrol.plugin.PluginRewindImpact
import com.m57.hermescontrol.plugin.PluginRewindOutcome
import com.m57.hermescontrol.plugin.RegisteredPlugin
import com.m57.hermescontrol.ui.chat.fullbleed.BubbleAction

/**
 * The bubble action a plugin contributes, resolved for the transcript in front of the user.
 *
 * One action is hosted today; when a second plugin contributes one, the sheet grows a chooser rather
 * than the bubble growing a second icon. The label is read here because it is composable (plugins
 * localize themselves) and the bubble needs a plain string for its content description.
 */
@Composable
fun rememberUserBubbleAction(
    plugins: List<RegisteredPlugin>,
    canEdit: (ChatMessage) -> Boolean,
    isLiveTranscript: Boolean,
    onOpen: (ChatMessage) -> Unit,
): BubbleAction? {
    val registered = plugins.firstNotNullOfOrNull { plugin -> plugin.chatActions.firstOrNull() }
    if (registered == null) return null
    val label = registered.action.label()
    return remember(registered, label, canEdit, isLiveTranscript) {
        BubbleAction(
            icon = registered.action.icon,
            label = label,
            appliesTo = { message ->
                registered.action.appliesTo(
                    message.toPluginChatMessage(
                        canEdit = canEdit(message),
                        isLiveTranscript = isLiveTranscript,
                    ),
                )
            },
            onOpen = onOpen,
        )
    }
}

/**
 * Opens the sheet for [message]: the host builds the scope, so the plugin only ever sees what it is
 * allowed to act on and one suspending call that does it.
 */
@Composable
fun ChatEditHost(
    plugins: List<RegisteredPlugin>,
    message: ChatMessage,
    canEdit: Boolean,
    isLiveTranscript: Boolean,
    impact: PluginRewindImpact,
    onRewind: suspend (String) -> PluginRewindOutcome,
    onDismiss: () -> Unit,
) {
    PluginChatActionSheet(
        actions = plugins.flatMap { it.chatActions },
        message = message.toPluginChatMessage(canEdit = canEdit, isLiveTranscript = isLiveTranscript),
        impact = impact,
        onRewind = onRewind,
        onDismiss = onDismiss,
    )
}
