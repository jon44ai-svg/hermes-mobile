package com.m57.hermescontrol.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.R
import com.m57.hermescontrol.applock.ModalBottomSheet
import com.m57.hermescontrol.plugin.PluginChatActionScope
import com.m57.hermescontrol.plugin.PluginChatMessage
import com.m57.hermescontrol.plugin.PluginRewindImpact
import com.m57.hermescontrol.plugin.PluginRewindOutcome
import com.m57.hermescontrol.plugin.RegisteredChatAction

/**
 * Hosts a message's plugin actions in a sheet.
 *
 * One applicable action opens straight into its content — a list of one is a wasted tap. Several
 * actions get a chooser first, so a second plugin cannot end up rendering under the same title.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PluginChatActionSheet(
    actions: List<RegisteredChatAction>,
    message: PluginChatMessage,
    impact: PluginRewindImpact,
    onDismiss: () -> Unit,
    onRewind: suspend (String) -> PluginRewindOutcome,
) {
    val applicable = remember(actions, message) { actions.filter { it.action.appliesTo(message) } }
    if (applicable.isEmpty()) {
        LaunchedEffect(actions, message) { onDismiss() }
        return
    }
    var chosen by remember(applicable) { mutableStateOf(applicable.singleOrNull()) }
    val scope = remember(message, impact) { PluginChatActionScope(message, impact, onDismiss, onRewind) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        val action = chosen
        if (action == null) {
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Text(
                    text = stringResource(R.string.plugin_chat_action_chooser_title),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                applicable.forEach { registered ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable { chosen = registered }
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = registered.action.icon,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = registered.action.label(),
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        } else {
            action.action.content(scope)
        }
    }
}

/** The message as a plugin sees it. The host decides what is possible; the plugin decides what helps. */
fun ChatMessage.toPluginChatMessage(
    canEdit: Boolean,
    isLiveTranscript: Boolean,
): PluginChatMessage =
    PluginChatMessage(
        rowId = serverRowId ?: canonicalRestId?.substringAfterLast('-')?.toLongOrNull(),
        text = content,
        displayKind = displayKind,
        hasAttachments = !attachments.isNullOrEmpty(),
        isLiveTranscript = isLiveTranscript,
        canEdit = canEdit,
    )
