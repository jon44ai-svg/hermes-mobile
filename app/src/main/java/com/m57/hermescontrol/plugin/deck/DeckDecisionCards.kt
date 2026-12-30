package com.m57.hermescontrol.plugin.deck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.R
import com.m57.hermescontrol.theme.LocalHermesStatusColors
import com.m57.hermescontrol.ui.common.ExpressiveFilledTonalButton as FilledTonalButton
import com.m57.hermescontrol.ui.common.ExpressiveTextButton as TextButton

@Composable
internal fun DeckSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
) {
    Column(modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = 2.dp)) {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        if (detail != null) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ApprovalCard(
    card: DeckApprovalCard,
    busy: Boolean,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("deck_approval_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = card.title ?: stringResource(R.string.plugin_deck_unknown_session, card.key.takeLast(8)),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = stringResource(deckKindLabel(card.kind)),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = card.summary,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("deck_approval_summary"),
            )
            card.detail?.let { detail ->
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            card.risk?.let { risk ->
                Text(
                    text = risk,
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalHermesStatusColors.current.warning,
                    modifier = Modifier.testTag("deck_approval_risk"),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (card.canDeny) {
                    FilledTonalButton(onClick = onDeny, enabled = !busy, modifier = Modifier.testTag("deck_deny")) {
                        Text(stringResource(R.string.plugin_deck_deny))
                    }
                }
                if (card.canAllowOnce) {
                    FilledTonalButton(
                        onClick = onAllow,
                        enabled = !busy,
                        modifier = Modifier.testTag("deck_allow_once"),
                    ) {
                        Text(stringResource(R.string.plugin_deck_allow_once))
                    }
                }
                TextButton(
                    onClick = onOpen,
                    enabled = card.storedSessionId != null && !busy,
                    modifier = Modifier.testTag("deck_open"),
                ) {
                    Text(stringResource(R.string.plugin_deck_open))
                }
            }
        }
    }
}

@Composable
internal fun PromptCard(
    card: DeckPromptCard,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("deck_prompt_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = card.title ?: stringResource(R.string.plugin_deck_unknown_session, card.key.takeLast(8)),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text =
                    stringResource(
                        if (card.credential) {
                            R.string.plugin_deck_chip_credential
                        } else {
                            R.string.plugin_deck_chip_question
                        },
                    ),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text =
                    stringResource(
                        if (card.credential) {
                            R.string.plugin_deck_prompt_helper_credential
                        } else {
                            R.string.plugin_deck_prompt_helper_question
                        },
                    ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onOpen, enabled = card.storedSessionId != null) {
                Text(stringResource(R.string.plugin_deck_open))
            }
        }
    }
}

@Composable
internal fun DeckTextAction(
    text: String,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick) { Text(text) }
}

private fun deckKindLabel(kind: String): Int =
    when (kind) {
        "access" -> R.string.plugin_deck_kind_folder
        "network" -> R.string.plugin_deck_kind_site
        else -> R.string.plugin_deck_kind_command
    }
