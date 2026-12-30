package com.m57.hermescontrol.plugin.deck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.R
import com.m57.hermescontrol.ui.common.ExpressiveTextButton as TextButton

@Composable
internal fun DeckBulkDialog(
    bulk: DeckBulk,
    approvals: List<DeckApprovalCard>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val affected = approvals.filter { it.key in bulk.keys }
    com.m57.hermescontrol.applock.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (bulk.allow) R.string.plugin_deck_bulk_title_allow else R.string.plugin_deck_bulk_title_deny,
                ),
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.plugin_deck_bulk_note))
                affected.forEach { card ->
                    Text(
                        text =
                            stringResource(
                                R.string.plugin_deck_bulk_line,
                                card.title
                                    ?: stringResource(R.string.plugin_deck_unknown_session, card.key.takeLast(8)),
                                card.summary,
                            ),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    stringResource(
                        if (bulk.allow) {
                            R.string.plugin_deck_bulk_confirm_allow
                        } else {
                            R.string.plugin_deck_bulk_confirm_deny
                        },
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
internal fun DeckStopDialog(
    row: DeckSessionRow,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    com.m57.hermescontrol.applock.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_deck_stop_title)) },
        text = {
            Text(
                stringResource(
                    R.string.plugin_deck_stop_body,
                    row.title ?: stringResource(R.string.plugin_deck_unknown_session, row.storedSessionId.take(8)),
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.plugin_deck_stop_confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
