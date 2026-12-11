package com.m57.hermescontrol.plugin.edit

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.ui.res.stringResource
import com.m57.hermescontrol.R
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginChatAction
import com.m57.hermescontrol.plugin.PluginManifest

/**
 * Edit a message you already sent.
 *
 * The plugin owns the affordance, the editor and the words. The host owns the rewrite: it evaluates
 * [PluginChatAction.appliesTo] against a message the gateway can address, and performs the rewind the
 * sheet asks for, so no plugin touches the socket or the transcript.
 */
object EditMessagePlugin : HermesPlugin {
    override val manifest =
        PluginManifest(
            id = "edit_message",
            name = "Edit message",
            version = "1.0.0",
            description = "Rewrite one of your messages and re-run the agent from there.",
        )

    override val chatActions =
        listOf(
            PluginChatAction(
                id = "edit",
                icon = Icons.Filled.Edit,
                label = { stringResource(R.string.plugin_edit_message_action) },
                // Only a real user turn the host can address can be rewritten. A just-sent bubble may
                // not carry a row id yet; the host resolves it on commit, so addressability is its call,
                // not a row-id sample taken at render time. Attachments are not carried across a rewind
                // yet, so a message that has them keeps its text frozen.
                appliesTo = { message ->
                    message.canEdit &&
                        message.displayKind == null &&
                        !message.hasAttachments &&
                        message.isLiveTranscript
                },
                content = { scope -> EditMessageSheet(scope) },
            ),
        )
}
