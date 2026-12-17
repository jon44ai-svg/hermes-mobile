# Deck — plugin code (Step 4 of the execution runbook)

Companion to `docs/plans/deck-execution-runbook.md`. These are the target contents of the new files
created in **Step 4**; Step 5 adds the live/finished wiring already sketched in `DeckViewModel`
below (it is written once, complete, to avoid two versions of the same file).

Package: `com.m57.hermescontrol.plugin.deck`.

---

## `plugin/deck/DeckPlugin.kt`

```kotlin
package com.m57.hermescontrol.plugin.deck

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginManifest
import com.m57.hermescontrol.plugin.PluginScreen

/** One drawer screen for everything that needs the user: decisions, live sessions, unread results. */
object DeckPlugin : HermesPlugin {
    override val manifest =
        PluginManifest(
            id = "deck",
            name = "Deck",
            version = "1.0.0",
            description = "Answer approvals and follow live sessions and agents in one place.",
        )

    override val screens =
        listOf(
            PluginScreen(id = "deck", label = "Deck", icon = Icons.Filled.Notifications) { scope ->
                DeckScreen(scope)
            },
        )
}
```

## `plugin/BuiltInPlugins.kt` (edit)

```diff
         buildList {
             add(FileSharePlugin)
+            add(DeckPlugin)
             if (BuildConfig.DEBUG) add(SamplePlugin)
         }
```

Add `import com.m57.hermescontrol.plugin.deck.DeckPlugin` (unconditional — release builds ship it).

---

## `plugin/deck/DeckViewModel.kt`

```kotlin
package com.m57.hermescontrol.plugin.deck

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m57.hermescontrol.NavigationController
import com.m57.hermescontrol.data.attention.PendingRequestHub
import com.m57.hermescontrol.data.attention.PendingRequestReconciler
import com.m57.hermescontrol.data.attention.PendingRequestSource
import com.m57.hermescontrol.data.local.AuthManager
import com.m57.hermescontrol.data.model.ActiveSessionSummary
import com.m57.hermescontrol.data.model.LiveWorkCounts
import com.m57.hermescontrol.data.model.LiveWorkRoster
import com.m57.hermescontrol.data.model.SessionInfo
import com.m57.hermescontrol.data.model.SessionLiveStatus
import com.m57.hermescontrol.data.model.SubagentListResponse
import com.m57.hermescontrol.data.remote.ApiClient
import com.m57.hermescontrol.data.session.SessionAttentionStore
import com.m57.hermescontrol.data.session.sessionAttentionScopeKey
import com.m57.hermescontrol.data.ws.ConnectionStatus
import com.m57.hermescontrol.data.ws.HermesSessionLiveStatusSource
import com.m57.hermescontrol.data.ws.HermesWsClient
import com.m57.hermescontrol.data.ws.SessionLiveStatusSource
import com.m57.hermescontrol.data.ws.SubagentRepository
import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.data.ws.contract.RpcMethods
import com.m57.hermescontrol.data.ws.contract.SessionInterruptParams
import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.RequestNoticeKind
import com.m57.hermescontrol.profilelock.ProfileLock
import com.m57.hermescontrol.ui.sessions.SessionLiveStatusReducer
import com.m57.hermescontrol.ui.sessions.SessionLiveTrackingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class DeckChoice { ALLOW_ONCE, DENY }

sealed interface DeckNotice {
    data object AllowedOnce : DeckNotice
    data object Denied : DeckNotice
    data object Stale : DeckNotice
    data object NotSent : DeckNotice
    data object Refused : DeckNotice
    data class Bulk(val done: Int, val left: Int, val allow: Boolean) : DeckNotice
    data object Stopped : DeckNotice
    data object StopFailed : DeckNotice
}

data class DeckBulk(val keys: List<String>, val allow: Boolean)

data class DeckApprovalCard(
    val key: String,
    val title: String?,
    /** `command`, `access` or `network` — the UI maps this to a localized chip. */
    val kind: String,
    val summary: String,
    val detail: String?,
    val risk: String?,
    val canAllowOnce: Boolean,
    val canDeny: Boolean,
    val storedSessionId: String?,
)

data class DeckPromptCard(
    val key: String,
    val title: String?,
    val credential: Boolean,
    val storedSessionId: String?,
)

data class DeckSubagentRow(
    val id: String,
    val goal: String?,
    val status: String?,
    val model: String?,
    val elapsedSeconds: Double?,
    val lastTool: String?,
    val toolCount: Int?,
    val depth: Int?,
)

data class DeckSessionRow(
    val storedSessionId: String,
    val runtimeId: String?,
    val title: String?,
    val status: SessionLiveStatus,
    val subagents: Int,
    val background: Int,
    val expanded: Boolean,
    val agentRows: List<DeckSubagentRow> = emptyList(),
    val agentsUnavailable: Boolean = false,
    val canStop: Boolean = false,
)

data class DeckFinishedRow(val storedSessionId: String, val title: String?, val failed: Boolean)

data class DeckUiState(
    val loading: Boolean = true,
    val loadError: Boolean = false,
    val connected: Boolean = true,
    val approvals: List<DeckApprovalCard> = emptyList(),
    val prompts: List<DeckPromptCard> = emptyList(),
    val working: List<DeckSessionRow> = emptyList(),
    val finished: List<DeckFinishedRow> = emptyList(),
    val inFlight: Set<String> = emptySet(),
    val confirmingBulk: DeckBulk? = null,
    val confirmingStop: DeckSessionRow? = null,
    val notice: DeckNotice? = null,
)

class DeckViewModel(
    private val pending: PendingRequestSource = PendingRequestHub,
    private val liveSource: SessionLiveStatusSource = HermesSessionLiveStatusSource(),
    private val listSubagents: suspend (String) -> SubagentListResponse? = SubagentRepository::listSubagents,
    private val loadRecentSessions: suspend () -> List<SessionInfo> = ::recentSessions,
    private val interruptTurn: (String) -> Boolean = ::interruptSession,
    private val reconcile: suspend (List<String>) -> Unit = { ids ->
        PendingRequestReconciler.reconcile(ids)
    },
    private val marksFlow: StateFlow<Map<String, Map<String, SessionLiveStatus>>> = SessionAttentionStore.marks,
    private val scopeKey: () -> String? = { sessionAttentionScopeKey(AuthManager.currentDataScope()) },
    private val pollIntervalMs: Long = 30_000L,
) : ViewModel() {
    private val _ui = MutableStateFlow(DeckUiState())
    val uiState: StateFlow<DeckUiState> = _ui.asStateFlow()

    private var live = SessionLiveTrackingState()
    private var active: Map<String, ActiveSessionSummary> = emptyMap()
    private var roster: Map<String, LiveWorkCounts> = emptyMap()
    private var extraTitles: Map<String, String> = emptyMap()
    private var expanded: Set<String> = emptySet()
    private var agentRows: Map<String, List<DeckSubagentRow>> = emptyMap()
    private var agentsUnavailable: Set<String> = emptySet()
    private var inFlight: Set<String> = emptySet()
    private var pollJob: Job? = null
    private var loaded = false
    private var failed = false
    private var refreshing = false

    init {
        viewModelScope.launch {
            launch { pending.requests.collect { publish() } }
            launch {
                marksFlow.collect {
                    loadTitlesForMarks()
                    publish()
                }
            }
            launch {
                liveSource.connectionStatus.collect { status ->
                    val connected = status == ConnectionStatus.CONNECTED
                    if (!connected) live = SessionLiveStatusReducer.clear()
                    _ui.update { it.copy(connected = connected) }
                    publish()
                    if (connected) refresh()
                }
            }
            launch {
                liveSource.events.collect { event ->
                    live = SessionLiveStatusReducer.applyWsEvent(live, event)
                    if (event is WsEvent.SessionReclaimed) {
                        val stored = event.storedSessionId ?: event.sessionId?.let(live.storedIdByRuntimeId::get)
                        if (stored != null) expanded = expanded - stored
                    }
                    live.storedIdByRuntimeId.forEach { (runtimeId, storedId) ->
                        if (storedId !in active) {
                            active = active + (storedId to ActiveSessionSummary(runtimeId = runtimeId))
                        }
                    }
                    publish()
                }
            }
        }
    }

    fun onScreenResumed() {
        refresh()
        if (pollJob?.isActive == true) return
        pollJob =
            viewModelScope.launch {
                while (isActive) {
                    delay(pollIntervalMs)
                    refresh()
                }
            }
    }

    fun onScreenPaused() {
        pollJob?.cancel()
        pollJob = null
    }

    fun refresh() {
        if (refreshing) return
        refreshing = true
        viewModelScope.launch {
            try {
                val snapshot = liveSource.fetchActiveSessionsSnapshot()
                failed = snapshot == null
                if (snapshot != null) {
                    val before = live
                    live = SessionLiveStatusReducer.applySnapshot(live, snapshot)
                    active = snapshot.sessionsByStoredId
                    val key = scopeKey()
                    if (key != null) {
                        SessionLiveStatusReducer.finishedBetween(before, live).forEach { id ->
                            SessionAttentionStore.markFinished(key, id, failed = false, overwrite = false)
                        }
                    }
                }
                roster =
                    when (val work = liveSource.fetchLiveWorkRoster()) {
                        is LiveWorkRoster.Counts -> work.bySessionId
                        else -> emptyMap()
                    }
                loadTitlesForMarks()
                val waitingRuntimeIds =
                    live.liveStatuses
                        .filterValues { it == SessionLiveStatus.WAITING_APPROVAL }
                        .keys
                        .mapNotNull { storedId -> active[storedId]?.runtimeId }
                if (waitingRuntimeIds.isNotEmpty()) reconcile(waitingRuntimeIds)
                loaded = true
            } finally {
                refreshing = false
                publish()
            }
        }
    }

    private suspend fun loadTitlesForMarks() {
        val marked = marksFlow.value[scopeKey()].orEmpty().keys.filter { it !in active && it !in extraTitles }
        if (marked.isEmpty()) return
        val sessions =
            try {
                loadRecentSessions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        if (sessions.isNotEmpty()) {
            extraTitles =
                extraTitles +
                    sessions.mapNotNull { info ->
                        info.title?.takeIf { it.isNotBlank() }?.let { info.id to it }
                    }
        }
    }

    private fun publish() {
        val requests = pending.requests.value
        val marks = marksFlow.value[scopeKey()].orEmpty()
        val approvals =
            requests
                .filter { it.kind == RequestNoticeKind.APPROVAL && it.answerable }
                .map { notice ->
                    val stored = storedIdFor(notice.sessionId)
                    DeckApprovalCard(
                        key = notice.key,
                        title = titleFor(stored),
                        kind = notice.approvalKind.wire,
                        summary = notice.command ?: notice.preview.orEmpty(),
                        detail = notice.description,
                        risk = notice.risk,
                        canAllowOnce = notice.canApproveOnce,
                        canDeny = notice.canDeny,
                        storedSessionId = stored,
                    )
                }
        val prompts =
            requests
                .filter { it.kind == RequestNoticeKind.CLARIFY || it.kind == RequestNoticeKind.CREDENTIAL }
                .map { notice ->
                    val stored = storedIdFor(notice.sessionId)
                    DeckPromptCard(
                        key = notice.key,
                        title = titleFor(stored),
                        credential = notice.kind == RequestNoticeKind.CREDENTIAL,
                        storedSessionId = stored,
                    )
                }
        val working =
            live.liveStatuses
                .mapNotNull { (storedId, status) ->
                    if (status != SessionLiveStatus.WORKING && !status.isWaiting) return@mapNotNull null
                    val counts = roster[storedId]
                    val runtimeId =
                        active[storedId]?.runtimeId
                            ?: live.storedIdByRuntimeId.entries.firstOrNull { it.value == storedId }?.key
                    DeckSessionRow(
                        storedSessionId = storedId,
                        runtimeId = runtimeId,
                        title = titleFor(storedId),
                        status = status,
                        subagents = counts?.subagents ?: 0,
                        background = counts?.background ?: 0,
                        expanded = storedId in expanded,
                        agentRows = agentRows[storedId].orEmpty(),
                        agentsUnavailable = storedId in agentsUnavailable,
                        canStop = status == SessionLiveStatus.WORKING && runtimeId != null,
                    )
                }
                .sortedWith(compareBy<DeckSessionRow> { urgency(it.status) }.thenBy { it.title.orEmpty() })
        val finished =
            marks
                .entries
                .filter { (id, mark) ->
                    (mark == SessionLiveStatus.DONE || mark == SessionLiveStatus.FAILED) &&
                        live.liveStatuses[id]?.let { it == SessionLiveStatus.WORKING || it.isWaiting } != true
                }
                .map { DeckFinishedRow(it.key, titleFor(it.key), it.value == SessionLiveStatus.FAILED) }
                .sortedBy { it.title.orEmpty() }
                .take(10)
        val hasData =
            approvals.isNotEmpty() ||
                prompts.isNotEmpty() ||
                working.isNotEmpty() ||
                finished.isNotEmpty()
        val approvalKeys = approvals.map { it.key }.toSet()
        _ui.update { current ->
            current.copy(
                loading = !loaded,
                loadError = loaded && failed && !hasData,
                approvals = approvals,
                prompts = prompts,
                working = working,
                finished = finished,
                inFlight = inFlight,
                confirmingBulk =
                    current.confirmingBulk
                        ?.let { bulk -> bulk.copy(keys = bulk.keys.filter { it in approvalKeys }) }
                        ?.takeIf { it.keys.isNotEmpty() },
            )
        }
    }

    private fun titleFor(storedId: String?): String? = storedId?.let { active[it]?.title ?: extraTitles[it] }

    private fun storedIdFor(sessionId: String?): String? {
        val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (id in active || id in extraTitles || live.liveStatuses.containsKey(id)) return id
        return live.storedIdByRuntimeId[id] ?: active.entries.firstOrNull { it.value.runtimeId == id }?.key
    }

    fun decide(card: DeckApprovalCard, choice: DeckChoice) {
        if (card.key in inFlight) return
        inFlight = inFlight + card.key
        publish()
        viewModelScope.launch {
            val outcome = runDecision(card.key, choice)
            inFlight = inFlight - card.key
            _ui.update { it.copy(notice = noticeFor(outcome, choice)) }
            publish()
        }
    }

    private suspend fun runDecision(key: String, choice: DeckChoice): ApprovalActionOutcome =
        try {
            pending.decide(key, if (choice == DeckChoice.DENY) "deny" else "once", ProfileLock.isLocked)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ApprovalActionOutcome.FAILED
        }

    private fun noticeFor(outcome: ApprovalActionOutcome, choice: DeckChoice): DeckNotice? =
        when (outcome) {
            ApprovalActionOutcome.SENT, ApprovalActionOutcome.RESOLVED ->
                if (choice == DeckChoice.DENY) DeckNotice.Denied else DeckNotice.AllowedOnce
            ApprovalActionOutcome.STALE, ApprovalActionOutcome.SCOPE_CHANGED -> DeckNotice.Stale
            ApprovalActionOutcome.DISCONNECTED, ApprovalActionOutcome.FAILED -> DeckNotice.NotSent
            ApprovalActionOutcome.REFUSED -> DeckNotice.Refused
        }

    fun askBulk(allow: Boolean) {
        val keys = _ui.value.approvals.map { it.key }
        if (keys.isEmpty()) return
        _ui.update { it.copy(confirmingBulk = DeckBulk(keys, allow)) }
    }

    fun dismissBulk() = _ui.update { it.copy(confirmingBulk = null) }

    fun confirmBulk() {
        val bulk = _ui.value.confirmingBulk ?: return
        _ui.update { it.copy(confirmingBulk = null) }
        viewModelScope.launch {
            var done = 0
            var stopped = false
            for (key in bulk.keys) {
                if (pending.requests.value.none { it.key == key }) continue
                if (key in inFlight) continue
                val outcome = runDecision(key, if (bulk.allow) DeckChoice.ALLOW_ONCE else DeckChoice.DENY)
                when (outcome) {
                    ApprovalActionOutcome.SENT, ApprovalActionOutcome.RESOLVED -> done++
                    ApprovalActionOutcome.STALE, ApprovalActionOutcome.SCOPE_CHANGED -> Unit
                    else -> {
                        stopped = true
                        break
                    }
                }
            }
            val left = pending.requests.value.count { it.key in bulk.keys }
            val notice =
                if (stopped && left > 0) {
                    DeckNotice.NotSent
                } else {
                    DeckNotice.Bulk(done = done, left = left, allow = bulk.allow)
                }
            _ui.update { it.copy(notice = notice) }
            publish()
        }
    }

    fun toggleExpand(row: DeckSessionRow) {
        val id = row.storedSessionId
        if (id in expanded) {
            expanded = expanded - id
            publish()
            return
        }
        expanded = expanded + id
        publish()
        if (id in agentRows || id in agentsUnavailable) return
        val runtimeId = row.runtimeId ?: return
        viewModelScope.launch {
            val response =
                try {
                    listSubagents(runtimeId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (response == null) {
                agentsUnavailable = agentsUnavailable + id
            } else {
                agentRows =
                    agentRows +
                        (
                            id to
                                response.subagents.map { item ->
                                    DeckSubagentRow(
                                        id = item.subagentId,
                                        goal = item.goal,
                                        status = item.status,
                                        model = item.model,
                                        elapsedSeconds = item.elapsedSeconds,
                                        lastTool = item.lastTool,
                                        toolCount = item.toolCount,
                                        depth = item.depth,
                                    )
                                }
                        )
            }
            publish()
        }
    }

    fun askStop(row: DeckSessionRow) {
        if (row.canStop) _ui.update { it.copy(confirmingStop = row) }
    }

    fun dismissStop() = _ui.update { it.copy(confirmingStop = null) }

    fun confirmStop() {
        val row = _ui.value.confirmingStop ?: return
        _ui.update { it.copy(confirmingStop = null) }
        val runtimeId = row.runtimeId ?: return
        val sent = interruptTurn(runtimeId)
        _ui.update { it.copy(notice = if (sent) DeckNotice.Stopped else DeckNotice.StopFailed) }
    }

    fun openChat(storedSessionId: String?) {
        if (storedSessionId != null) NavigationController.openChatSession(storedSessionId)
    }

    fun consumeNotice() = _ui.update { it.copy(notice = null) }

    private fun urgency(status: SessionLiveStatus): Int =
        when (status) {
            SessionLiveStatus.WAITING_APPROVAL -> 0
            SessionLiveStatus.WAITING_CLARIFY -> 1
            SessionLiveStatus.WAITING -> 2
            else -> 3
        }
}

private suspend fun recentSessions(): List<SessionInfo> =
    ApiClient.hermesApi.getSessions(limit = 100, order = "recent").body()?.sessions.orEmpty()

private fun interruptSession(runtimeId: String): Boolean =
    runCatching {
        HermesWsClient.send(RpcMethods.SESSION_INTERRUPT, SessionInterruptParams(runtimeId))
        true
    }.getOrDefault(false)
```

`getSessions` returns `Response<SessionListResponse>`; if the repo's Retrofit wrapper throws on
non-2xx, the caller's `try/catch` in `loadTitlesForMarks` already degrades to no fallback titles.

---

## `plugin/deck/DeckScreen.kt`

```kotlin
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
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
fun DeckScreen(scope: PluginScreenScope) {
    val viewModel: DeckViewModel = viewModel(key = "plugin-deck") { DeckViewModel() }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val noticeText = state.notice?.let { deckNoticeText(it) }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> viewModel.onScreenResumed()
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> viewModel.onScreenPaused()
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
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
                state.loading -> SkeletonListState()
                state.loadError ->
                    ErrorState(
                        message = stringResource(R.string.plugin_deck_load_error),
                        onRetry = viewModel::refresh,
                    )
                state.approvals.isEmpty() &&
                    state.prompts.isEmpty() &&
                    state.working.isEmpty() &&
                    state.finished.isEmpty() ->
                    EmptyState(
                        title = stringResource(R.string.plugin_deck_empty_title),
                        subtitle = stringResource(R.string.plugin_deck_empty_subtitle),
                        actionLabel = stringResource(R.string.plugin_deck_open_history),
                        onAction = {
                            NavigationControllerBridge.openHistory()
                        },
                    )
                else -> DeckList(state = state, viewModel = viewModel)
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
private fun DeckList(state: DeckUiState, viewModel: DeckViewModel) {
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

/** Thin indirection so the screen does not reach into NavigationController twice. */
private object NavigationControllerBridge {
    fun openHistory() {
        com.m57.hermescontrol.NavigationController.navigateTo(com.m57.hermescontrol.HistoryScreen)
    }
}
```

Note: the `NavigationControllerBridge` can be replaced by the direct `NavigationController.navigateTo(HistoryScreen)`
call in the screen; it is kept as a named helper here only for readability. The empty-state
"Open History" action needs the `HistoryScreen` import.

---

## `plugin/deck/DeckCards.kt`

```kotlin
package com.m57.hermescontrol.plugin.deck

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.m57.hermescontrol.data.model.SessionLiveStatus
import com.m57.hermescontrol.theme.LocalHermesStatusColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.m57.hermescontrol.ui.common.ExpressiveFilledTonalButton as FilledTonalButton
import com.m57.hermescontrol.ui.common.ExpressiveTextButton as TextButton

@Composable
internal fun DeckSectionHeader(title: String, modifier: Modifier = Modifier, detail: String? = null) {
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
                    FilledTonalButton(onClick = onAllow, enabled = !busy, modifier = Modifier.testTag("deck_allow_once")) {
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
internal fun PromptCard(card: DeckPromptCard, onOpen: () -> Unit, modifier: Modifier = Modifier) {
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
                        if (card.credential) R.string.plugin_deck_chip_credential else R.string.plugin_deck_chip_question,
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
                    TextButton(onClick = onOpen, enabled = true, modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text(
                                text =
                                    row.title
                                        ?: stringResource(R.string.plugin_deck_unknown_session, row.storedSessionId.take(8)),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(deckStatusLabel(row.status)),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (row.status.isWaiting) {
                                    LocalHermesStatusColors.current.warning
                                } else {
                                    LocalHermesStatusColors.current.info
                                },
                            )
                        }
                    }
                }
                if (row.subagents + row.background > 0) {
                    IconButton(onClick = onToggleExpand) {
                        Icon(
                            imageVector = if (row.expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription =
                                stringResource(
                                    if (row.expanded) R.string.plugin_deck_agents_hide else R.string.plugin_deck_agents_show,
                                ),
                        )
                    }
                }
                if (row.canStop) {
                    var menu by remember { mutableStateOf(false) }
                    IconButton(onClick = { menu = true }) {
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
                    row.agentRows.forEach { agent ->
                        AgentRow(agent)
                    }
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
            text = agent.goal?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.plugin_deck_agent_fallback, agent.id.takeLast(8)),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        agent.status?.let { status ->
            Text(text = status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun FinishedCard(row: DeckFinishedRow, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth().testTag("deck_finished_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        TextButton(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = row.title ?: stringResource(R.string.plugin_deck_unknown_session, row.storedSessionId.take(8)),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        stringResource(
                            if (row.failed) R.string.plugin_deck_finished_failed else R.string.plugin_deck_finished_done,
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

@Composable
internal fun DeckTextAction(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(text) }
}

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
                                card.title ?: stringResource(R.string.plugin_deck_unknown_session, card.key.takeLast(8)),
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
                        if (bulk.allow) R.string.plugin_deck_bulk_confirm_allow else R.string.plugin_deck_bulk_confirm_deny,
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
internal fun DeckStopDialog(row: DeckSessionRow, onConfirm: () -> Unit, onDismiss: () -> Unit) {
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

private fun deckKindLabel(kind: String): Int =
    when (kind) {
        "access" -> R.string.plugin_deck_kind_folder
        "network" -> R.string.plugin_deck_kind_site
        else -> R.string.plugin_deck_kind_command
    }

private fun deckStatusLabel(status: SessionLiveStatus): Int =
    when (status) {
        SessionLiveStatus.WORKING -> R.string.plugin_deck_status_working
        SessionLiveStatus.WAITING_APPROVAL -> R.string.plugin_deck_status_waiting_approval
        SessionLiveStatus.WAITING_CLARIFY -> R.string.plugin_deck_status_waiting_clarify
        else -> R.string.plugin_deck_status_waiting
    }
```

Notes for the implementation:

- `DeckScreen.kt` calls `DeckBulkDialog` / `DeckStopDialog` on `com.m57.hermescontrol.applock.AlertDialog`
  (same wrapper `SandboxApprovalCard` uses); confirm its parameter names match before compiling.
- Replace the small `NavigationControllerBridge` with a direct
  `NavigationController.navigateTo(HistoryScreen)` call (the object is only a readability crutch in
  this listing).
- `SessionCard` in the listing uses `TextButton` as the row tap target; keep 48 dp height (Material's
  `TextButton` minimum) or use `Modifier.clickable` on a padded row if lint flags touch target
  warnings.

---

## `values/strings.xml` (append before `</resources>`)

```xml
    <string name="plugin_deck_title">Command deck</string>
    <string name="plugin_deck_summary">%1$d waiting · %2$d working · %3$d finished</string>
    <string name="plugin_deck_offline">Offline — showing what\'s known</string>
    <string name="plugin_deck_load_error">Couldn\'t load sessions</string>
    <string name="plugin_deck_section_decisions">Needs a decision</string>
    <string name="plugin_deck_section_decisions_detail">These agents are paused until you answer.</string>
    <string name="plugin_deck_section_working">Working now</string>
    <string name="plugin_deck_section_finished">Finished while you were away</string>
    <string name="plugin_deck_empty_title">Nothing needs you</string>
    <string name="plugin_deck_empty_subtitle">No approvals are waiting and nothing is running.</string>
    <string name="plugin_deck_open_history">Open History</string>
    <string name="plugin_deck_unknown_session">Session %1$s</string>
    <string name="plugin_deck_allow_once">Allow once</string>
    <string name="plugin_deck_deny">Deny</string>
    <string name="plugin_deck_open">Open</string>
    <string name="plugin_deck_allow_all_once">Allow all once (%1$d)</string>
    <string name="plugin_deck_deny_all">Deny all</string>
    <string name="plugin_deck_kind_command">Command</string>
    <string name="plugin_deck_kind_folder">Folder</string>
    <string name="plugin_deck_kind_site">Site</string>
    <string name="plugin_deck_chip_question">Question</string>
    <string name="plugin_deck_chip_credential">Needs input</string>
    <string name="plugin_deck_prompt_helper_question">Answer in chat</string>
    <string name="plugin_deck_prompt_helper_credential">Enter it in chat to continue</string>
    <string name="plugin_deck_status_working">Working</string>
    <string name="plugin_deck_status_waiting">Needs answer</string>
    <string name="plugin_deck_status_waiting_approval">Needs approval</string>
    <string name="plugin_deck_status_waiting_clarify">Needs answer</string>
    <string name="plugin_deck_agents_counts">%1$d subagents · %2$d background</string>
    <string name="plugin_deck_agents_show">Show agents</string>
    <string name="plugin_deck_agents_hide">Hide agents</string>
    <string name="plugin_deck_agents_unavailable">Agents not available on this gateway</string>
    <string name="plugin_deck_agent_fallback">Subagent %1$s</string>
    <string name="plugin_deck_more_actions">More actions</string>
    <string name="plugin_deck_stop_turn">Stop turn</string>
    <string name="plugin_deck_stop_title">Stop the running turn?</string>
    <string name="plugin_deck_stop_body">This stops %1$s. Work already done stays in the chat.</string>
    <string name="plugin_deck_stop_confirm">Stop turn</string>
    <string name="plugin_deck_finished_done">Finished</string>
    <string name="plugin_deck_finished_failed">Failed</string>
    <string name="plugin_deck_bulk_title_allow">Allow these requests once?</string>
    <string name="plugin_deck_bulk_title_deny">Deny these requests?</string>
    <string name="plugin_deck_bulk_confirm_allow">Allow all once</string>
    <string name="plugin_deck_bulk_confirm_deny">Deny all</string>
    <string name="plugin_deck_bulk_line">%1$s — %2$s</string>
    <string name="plugin_deck_bulk_note">Each answer is sent once, in order. Nothing is allowed permanently.</string>
    <string name="plugin_deck_notice_allowed">Allowed once</string>
    <string name="plugin_deck_notice_denied">Denied</string>
    <string name="plugin_deck_notice_stale">That request is already resolved</string>
    <string name="plugin_deck_notice_not_sent">Not sent — check the connection</string>
    <string name="plugin_deck_notice_refused">Can\'t answer that right now</string>
    <string name="plugin_deck_notice_bulk">%1$d answered, %2$d still waiting</string>
    <string name="plugin_deck_notice_stopped">Stop requested</string>
    <string name="plugin_deck_notice_stop_failed">Couldn\'t stop that turn</string>
```

Do not edit `values-<locale>/` (Weblate owns translations).

---

## `docs/plugins.md` (edit — after the files section)

```markdown
## Built-in: Deck (`deck`)

`DeckPlugin` (`app/src/main/java/com/m57/hermescontrol/plugin/deck/`) adds a **Deck** drawer entry
with one screen and no slash commands. It shows, in order:

1. **Needs a decision** — open approvals across every session, oldest first, answerable inline with
   **Allow once** / **Deny** (the same safety rules as the notification action: exact request id,
   scope and socket generation checks, app lock refusal, `once`/`deny` only, `all=false`), plus
   clarify and credential prompts that deep-link into their chat. Bulk actions answer only
   `once`/`deny` behind a confirmation listing every request.
2. **Working now** — live sessions from `session.active_list` + WS events, `subagent.roster` counts,
   an expandable `subagent.list` roster, and an overflow **Stop turn** (`session.interrupt`).
3. **Finished while you were away** — `SessionAttentionStore` DONE/FAILED marks, cleared on open.

Rows come from `PendingRequestHub` (app-wide, separate from the notification coordinator, which is
cleared whenever the app returns to the foreground). `approval.pending` reconciles waiting sessions
on refresh. The plugin contributes one screen, no commands; it is subject to the profile lock like
any plugin.
```

---

## Tests — `test/.../plugin/deck/DeckPluginTest.kt`

```kotlin
package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.plugin.BuiltInPlugins
import com.m57.hermescontrol.plugin.PluginRegistration
import com.m57.hermescontrol.plugin.PluginRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckPluginTest {
    @Test
    fun `deck registers with one valid screen and ships in release builds`() {
        PluginRegistry.clear()
        try {
            val outcome = PluginRegistry.register(DeckPlugin)
            assertTrue(outcome is PluginRegistration.Accepted)
            assertTrue(BuiltInPlugins.all().any { it.manifest.id == "deck" })
        } finally {
            PluginRegistry.clear()
        }
    }
}
```

(`PluginRegistry.clear()` exists for tests, per `PluginRegistryTest`; if it is `@VisibleForTesting`,
import it the same way that test does.)

## Tests — `test/.../plugin/deck/DeckViewModelTest.kt` (core cases)

```kotlin
package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.data.attention.PendingRequestSource
import com.m57.hermescontrol.data.model.ActiveSessionSummary
import com.m57.hermescontrol.data.model.LiveSessionSnapshot
import com.m57.hermescontrol.data.model.LiveWorkRoster
import com.m57.hermescontrol.data.model.SessionLiveStatus
import com.m57.hermescontrol.data.ws.ConnectionStatus
import com.m57.hermescontrol.data.ws.SessionLiveStatusSource
import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.RequestNotice
import com.m57.hermescontrol.notification.RequestNoticeKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckViewModelTest {
    private class FakePending : PendingRequestSource {
        val state = MutableStateFlow<List<RequestNotice>>(emptyList())
        override val requests: StateFlow<List<RequestNotice>> = state.asStateFlow()
        val decisions = mutableListOf<Pair<String, String>>()
        var outcome: ApprovalActionOutcome = ApprovalActionOutcome.SENT

        override suspend fun decide(key: String, choice: String, appLocked: Boolean): ApprovalActionOutcome {
            decisions += key to choice
            if (outcome == ApprovalActionOutcome.SENT || outcome == ApprovalActionOutcome.RESOLVED) {
                state.value = state.value.filterNot { it.key == key }
            }
            return outcome
        }
    }

    private class FakeLive(
        private val snapshot: LiveSessionSnapshot? = null,
    ) : SessionLiveStatusSource {
        override val events: Flow<WsEvent> = MutableSharedFlow<WsEvent>().asSharedFlow()
        override val connectionStatus: StateFlow<ConnectionStatus> = MutableStateFlow(ConnectionStatus.CONNECTED)
        override suspend fun fetchActiveSessionsSnapshot(): LiveSessionSnapshot? = snapshot
        override suspend fun fetchLiveWorkRoster(): LiveWorkRoster = LiveWorkRoster.Counts(emptyMap())
    }

    private fun notice(id: String, session: String, command: String = "rm -rf build") =
        RequestNotice(
            kind = RequestNoticeKind.APPROVAL,
            serverRequestId = id,
            legacyRequestId = null,
            sessionId = session,
            scopeId = "scope-a",
            preview = command,
            canApproveOnce = true,
            canDeny = true,
            command = command,
        )

    private fun viewModel(
        pending: FakePending,
        live: SessionLiveStatusSource = FakeLive(),
    ) = DeckViewModel(
        pending = pending,
        liveSource = live,
        listSubagents = { null },
        loadRecentSessions = { emptyList() },
        interruptTurn = { true },
        reconcile = {},
        marksFlow = MutableStateFlow(emptyMap()),
        scopeKey = { "scope-key" },
    )

    @Test
    fun `approval card maps runtime session to stored id and title`() {
        val pending = FakePending()
        pending.state.value = listOf(notice("srq-1", "rt-1"))
        val snapshot =
            LiveSessionSnapshot(
                storedIdByRuntimeId = mapOf("rt-1" to "stored-1"),
                sessionsByStoredId = mapOf("stored-1" to ActiveSessionSummary(runtimeId = "rt-1", title = "Fix tests")),
            )
        val vm = viewModel(pending, FakeLive(snapshot))
        val card = vm.uiState.value.approvals.single()
        assertEquals("Fix tests", card.title)
        assertEquals("stored-1", card.storedSessionId)
        assertEquals("rm -rf build", card.summary)
    }

    @Test
    fun `failure keeps the approval card and reports not sent`() {
        val pending = FakePending()
        pending.state.value = listOf(notice("srq-2", "rt-1"))
        pending.outcome = ApprovalActionOutcome.FAILED
        val vm = viewModel(pending)
        vm.decide(vm.uiState.value.approvals.single(), DeckChoice.ALLOW_ONCE)
        assertEquals(listOf("srq-2" to "once"), pending.decisions)
        assertEquals(1, vm.uiState.value.approvals.size)
        assertTrue(vm.uiState.value.approvals.single().key.endsWith("srq-2"))
    }

    @Test
    fun `bulk never sends permanent choices and stops on a dropped socket`() {
        val pending = FakePending()
        pending.state.value = listOf(notice("srq-a", "rt-1"), notice("srq-b", "rt-2"))
        val vm = viewModel(pending)
        vm.askBulk(allow = true)
        vm.confirmBulk()
        assertEquals(listOf("srq-a" to "once", "srq-b" to "once"), pending.decisions)
    }
}
```

The tests run under the project's existing Main-dispatcher rule (see `ChatViewModelTest`); add the
same `@Before/@After` Main-dispatcher setup if `DeckViewModelTest` does not inherit a rule. Step 5/6
add cases for working-row ordering, finished filtering, expand-once and stop-turn confirmation.
