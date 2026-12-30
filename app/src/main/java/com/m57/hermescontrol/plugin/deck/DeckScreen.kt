package com.m57.hermescontrol.plugin.deck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.m57.hermescontrol.HistoryScreen
import com.m57.hermescontrol.NavigationController
import com.m57.hermescontrol.R
import com.m57.hermescontrol.plugin.PluginScreenScope
import com.m57.hermescontrol.ui.common.EmptyState
import com.m57.hermescontrol.ui.common.ErrorState
import com.m57.hermescontrol.ui.common.HermesScaffold
import com.m57.hermescontrol.ui.common.NavIcon
import com.m57.hermescontrol.ui.common.SkeletonListState

private val listPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
private val rowSpacing = Arrangement.spacedBy(8.dp)

@Composable
internal fun DeckScreen(scope: PluginScreenScope) {
    val viewModel: DeckViewModel = viewModel(key = "plugin-deck") { DeckViewModel() }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.notice?.let { deckNoticeText(it) }

    LifecycleResumeEffect(viewModel) {
        viewModel.onScreenResumed()
        onPauseOrDispose { viewModel.onScreenPaused() }
    }

    LaunchedEffect(noticeText) {
        val text = noticeText ?: return@LaunchedEffect
        snackbar.showSnackbar(text)
        viewModel.consumeNotice()
    }

    HermesScaffold(
        title = { Text(stringResource(R.string.plugin_deck_title)) },
        navigationIcon = NavIcon.Menu(scope.openDrawer),
        onRefresh = viewModel::refresh,
        isRefreshing = state.loading,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { _ ->
        Column(modifier = Modifier.fillMaxSize()) {
            when {
                state.loading -> {
                    SkeletonListState()
                }

                state.loadError -> {
                    ErrorState(
                        message = stringResource(R.string.plugin_deck_load_error),
                        onRetry = viewModel::refresh,
                    )
                }

                state.approvals.isEmpty() &&
                    state.prompts.isEmpty() &&
                    state.working.isEmpty() &&
                    state.finished.isEmpty() -> {
                    EmptyState(
                        title = stringResource(R.string.plugin_deck_empty_title),
                        subtitle = stringResource(R.string.plugin_deck_empty_subtitle),
                        actionLabel = stringResource(R.string.plugin_deck_open_history),
                        onAction = { NavigationController.navigateTo(HistoryScreen) },
                    )
                }

                else -> {
                    DeckList(state = state, viewModel = viewModel)
                }
            }
        }
        state.confirmingBulk?.let { bulk ->
            DeckBulkDialog(
                bulk = bulk,
                approvals = state.approvals,
                onConfirm = viewModel::confirmBulk,
                onDismiss = viewModel::dismissBulk,
            )
        }
        state.confirmingStop?.let { row ->
            DeckStopDialog(
                row = row,
                onConfirm = viewModel::confirmStop,
                onDismiss = viewModel::dismissStop,
            )
        }
    }
}

@Composable
private fun DeckList(
    state: DeckUiState,
    viewModel: DeckViewModel,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = listPadding,
        verticalArrangement = rowSpacing,
    ) {
        item(key = "summary") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text =
                        stringResource(
                            R.string.plugin_deck_summary,
                            state.approvals.size + state.prompts.size,
                            state.working.size,
                            state.finished.size,
                        ),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!state.connected) {
                    Text(
                        text = stringResource(R.string.plugin_deck_offline),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (state.approvals.isNotEmpty() || state.prompts.isNotEmpty()) {
            item(key = "header_decisions") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    DeckSectionHeader(
                        title = stringResource(R.string.plugin_deck_section_decisions),
                        detail = stringResource(R.string.plugin_deck_section_decisions_detail),
                    )
                    if (state.approvals.size >= 2) {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            DeckTextAction(
                                text = stringResource(R.string.plugin_deck_allow_all_once, state.approvals.size),
                                onClick = { viewModel.askBulk(allow = true) },
                            )
                            DeckTextAction(
                                text = stringResource(R.string.plugin_deck_deny_all),
                                onClick = { viewModel.askBulk(allow = false) },
                            )
                        }
                    }
                }
            }
            items(state.approvals, key = { "approval:${it.key}" }) { card ->
                ApprovalCard(
                    card = card,
                    busy = card.key in state.inFlight,
                    onAllow = { viewModel.decide(card, DeckChoice.ALLOW_ONCE) },
                    onDeny = { viewModel.decide(card, DeckChoice.DENY) },
                    onOpen = { viewModel.openChat(card.storedSessionId) },
                )
            }
            items(state.prompts, key = { "prompt:${it.key}" }) { prompt ->
                PromptCard(card = prompt, onOpen = { viewModel.openChat(prompt.storedSessionId) })
            }
        }
        if (state.working.isNotEmpty()) {
            item(key = "header_working") {
                DeckSectionHeader(title = stringResource(R.string.plugin_deck_section_working))
            }
            items(state.working, key = { "session:${it.storedSessionId}" }) { row ->
                SessionCard(
                    row = row,
                    onOpen = { viewModel.openChat(row.storedSessionId) },
                    onToggleExpand = { viewModel.toggleExpand(row) },
                    onStop = { viewModel.askStop(row) },
                )
            }
        }
        if (state.finished.isNotEmpty()) {
            item(key = "header_finished") {
                DeckSectionHeader(title = stringResource(R.string.plugin_deck_section_finished))
            }
            items(state.finished, key = { "finished:${it.storedSessionId}" }) { row ->
                FinishedCard(row = row, onOpen = { viewModel.openChat(row.storedSessionId) })
            }
        }
    }
}

@Composable
private fun deckNoticeText(notice: DeckNotice): String =
    when (notice) {
        DeckNotice.AllowedOnce -> stringResource(R.string.plugin_deck_notice_allowed)
        DeckNotice.Denied -> stringResource(R.string.plugin_deck_notice_denied)
        DeckNotice.Stale -> stringResource(R.string.plugin_deck_notice_stale)
        DeckNotice.NotSent -> stringResource(R.string.plugin_deck_notice_not_sent)
        DeckNotice.Refused -> stringResource(R.string.plugin_deck_notice_refused)
        is DeckNotice.Bulk -> stringResource(R.string.plugin_deck_notice_bulk, notice.done, notice.left)
        DeckNotice.Stopped -> stringResource(R.string.plugin_deck_notice_stopped)
        DeckNotice.StopFailed -> stringResource(R.string.plugin_deck_notice_stop_failed)
    }
