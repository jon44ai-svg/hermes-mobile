package com.m57.hermescontrol.plugin.edit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.R
import com.m57.hermescontrol.plugin.PluginChatActionScope
import com.m57.hermescontrol.plugin.PluginRewindImpact
import com.m57.hermescontrol.plugin.PluginRewindOutcome
import com.m57.hermescontrol.ui.common.ExpressiveButton
import com.m57.hermescontrol.ui.common.ExpressiveTextButton
import kotlinx.coroutines.launch

/**
 * The editor a user lands in after tapping Edit: their own text, the cost of the rewrite stated
 * plainly, and one button that does what its label says.
 *
 * Sending is the confirmation. There is no second dialog, because the impact card is already in front
 * of the user when they press it — and no "save only" mode, because a text edit the model never sees
 * would desync the transcript from the conversation.
 */
@Composable
fun EditMessageSheet(scope: PluginChatActionScope) {
    val original = scope.message.text
    var text by rememberSaveable(scope.message.rowId) { mutableStateOf(original) }
    var sending by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
    ) {
        Text(
            text = stringResource(R.string.plugin_edit_message_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            enabled = !sending,
            textStyle = MaterialTheme.typography.bodyMedium,
            label = { Text(stringResource(R.string.plugin_edit_message_field_label)) },
        )
        Spacer(Modifier.height(12.dp))
        ImpactCard(scope.impact)
        refusal?.let { message ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            ExpressiveTextButton(
                onClick = scope.close,
                enabled = !sending,
            ) {
                Text(stringResource(R.string.plugin_edit_message_cancel))
            }
            Spacer(Modifier.width(8.dp))
            ExpressiveButton(
                enabled = !sending && text.isNotBlank(),
                onClick = {
                    coroutineScope.launch {
                        sending = true
                        refusal = null
                        when (val outcome = scope.rewindAndResend(text.trim())) {
                            PluginRewindOutcome.Sent -> {
                                sending = false
                                scope.close()
                            }

                            is PluginRewindOutcome.Refused -> {
                                sending = false
                                refusal = outcome.notice
                            }

                            is PluginRewindOutcome.Unavailable -> {
                                sending = false
                                refusal = outcome.notice
                            }
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.plugin_edit_message_send))
            }
        }
    }
}

/**
 * What the rewrite costs, counted by the host. The tool caveat is not decoration: undo does not
 * replay side effects, so a user who edited because a tool misfired must know that.
 */
@Composable
private fun ImpactCard(impact: PluginRewindImpact) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(
                text =
                    stringResource(
                        R.string.plugin_edit_message_impact,
                        impact.removedMessages,
                        impact.removedTurns,
                        impact.toolCalls,
                    ),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Start,
            )
            if (impact.toolCalls > 0) {
                Text(
                    text = stringResource(R.string.plugin_edit_message_tool_caveat),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (impact.stopsRunningTurn) {
                Text(
                    text = stringResource(R.string.plugin_edit_message_stops_turn),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
