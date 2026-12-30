package com.m57.hermescontrol.plugin.deck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.R
import com.m57.hermescontrol.applock.DropdownMenu
import com.m57.hermescontrol.data.model.SessionLiveStatus
import com.m57.hermescontrol.theme.LocalHermesStatusColors
import com.m57.hermescontrol.ui.common.ExpressiveIconButton
import com.m57.hermescontrol.ui.common.ExpressiveTextButton as TextButton

@Composable
internal fun SessionCard(
    row: DeckSessionRow,
    onOpen: () -> Unit,
    onToggleExpand: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("deck_session_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text(
                                text =
                                    row.title
                                        ?: stringResource(
                                            R.string.plugin_deck_unknown_session,
                                            row.storedSessionId.take(8),
                                        ),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(deckStatusLabel(row.status)),
                                style = MaterialTheme.typography.bodySmall,
                                color =
                                    if (row.status.isWaiting) {
                                        LocalHermesStatusColors.current.warning
                                    } else {
                                        LocalHermesStatusColors.current.info
                                    },
                            )
                        }
                    }
                }
                if (row.subagents + row.background > 0) {
                    ExpressiveIconButton(onClick = onToggleExpand) {
                        Icon(
                            imageVector = if (row.expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription =
                                stringResource(
                                    if (row.expanded) {
                                        R.string.plugin_deck_agents_hide
                                    } else {
                                        R.string.plugin_deck_agents_show
                                    },
                                ),
                        )
                    }
                }
                if (row.canStop) {
                    var menu by remember { mutableStateOf(false) }
                    ExpressiveIconButton(onClick = { menu = true }) {
                        Icon(
                            imageVector = Icons.Filled.MoreVert,
                            contentDescription = stringResource(R.string.plugin_deck_more_actions),
                        )
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.plugin_deck_stop_turn)) },
                            onClick = {
                                menu = false
                                onStop()
                            },
                        )
                    }
                }
            }
            if (row.subagents + row.background > 0) {
                Text(
                    text = stringResource(R.string.plugin_deck_agents_counts, row.subagents, row.background),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (row.expanded) {
                if (row.agentsUnavailable) {
                    Text(
                        text = stringResource(R.string.plugin_deck_agents_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    row.agentRows.forEach { agent -> AgentRow(agent) }
                }
            }
        }
    }
}

@Composable
private fun AgentRow(agent: DeckSubagentRow) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("deck_agent_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text =
                agent.goal?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.plugin_deck_agent_fallback, agent.id.takeLast(8)),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        agent.status?.let { status ->
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun FinishedCard(
    row: DeckFinishedRow,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("deck_finished_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text =
                        row.title ?: stringResource(R.string.plugin_deck_unknown_session, row.storedSessionId.take(8)),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        stringResource(
                            if (row.failed) {
                                R.string.plugin_deck_finished_failed
                            } else {
                                R.string.plugin_deck_finished_done
                            },
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color =
                        if (row.failed) {
                            LocalHermesStatusColors.current.error
                        } else {
                            LocalHermesStatusColors.current.success
                        },
                )
            }
        }
    }
}

private fun deckStatusLabel(status: SessionLiveStatus): Int =
    when (status) {
        SessionLiveStatus.WORKING -> R.string.plugin_deck_status_working
        SessionLiveStatus.WAITING_APPROVAL -> R.string.plugin_deck_status_waiting_approval
        SessionLiveStatus.WAITING_CLARIFY -> R.string.plugin_deck_status_waiting_clarify
        else -> R.string.plugin_deck_status_waiting
    }
