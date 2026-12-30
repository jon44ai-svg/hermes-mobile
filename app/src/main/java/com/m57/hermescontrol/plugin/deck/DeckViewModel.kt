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

internal class DeckViewModel(
    private val pending: PendingRequestSource = PendingRequestHub,
    private val liveSource: SessionLiveStatusSource = HermesSessionLiveStatusSource(),
    private val listSubagents: suspend (String) -> SubagentListResponse? = SubagentRepository::listSubagents,
    private val loadRecentSessions: suspend () -> List<SessionInfo> = ::recentSessions,
    private val interruptTurn: (String) -> Boolean = ::interruptSession,
    private val reconcile: suspend (List<String>) -> Unit = { ids -> PendingRequestReconciler.reconcile(ids) },
    private val marksFlow: StateFlow<Map<String, Map<String, SessionLiveStatus>>> = SessionAttentionStore.marks,
    private val scopeKey: () -> String? = { sessionAttentionScopeKey(AuthManager.currentDataScope()) },
    private val pollIntervalMs: Long = 30_000L,
) : ViewModel() {
    private val _uiState = MutableStateFlow(DeckUiState())
    val uiState: StateFlow<DeckUiState> = _uiState.asStateFlow()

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
                    _uiState.update { it.copy(connected = connected) }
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
        val marks = scopeKey()?.let { marksFlow.value[it] }.orEmpty()
        val marked = marks.keys.filter { it !in active && it !in extraTitles }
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
        val marks = scopeKey()?.let { marksFlow.value[it] }.orEmpty()
        val approvals = approvalCards(requests, active, live, extraTitles)
        val prompts = promptCards(requests, active, live, extraTitles)
        val working = liveRows(live, active, roster, extraTitles, expanded, agentRows, agentsUnavailable)
        val finished = finishedRows(marks, live, active, extraTitles)
        val hasData =
            approvals.isNotEmpty() ||
                prompts.isNotEmpty() ||
                working.isNotEmpty() ||
                finished.isNotEmpty()
        val approvalKeys = approvals.map { it.key }.toSet()
        _uiState.update { current ->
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

    fun decide(
        card: DeckApprovalCard,
        choice: DeckChoice,
    ) {
        if (card.key in inFlight) return
        inFlight = inFlight + card.key
        publish()
        viewModelScope.launch {
            val outcome = runDecision(card.key, choice)
            inFlight = inFlight - card.key
            _uiState.update { it.copy(notice = noticeFor(outcome, choice)) }
            publish()
        }
    }

    private suspend fun runDecision(
        key: String,
        choice: DeckChoice,
    ): ApprovalActionOutcome =
        try {
            pending.decide(key, if (choice == DeckChoice.DENY) "deny" else "once", ProfileLock.isLocked)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ApprovalActionOutcome.FAILED
        }

    fun askBulk(allow: Boolean) {
        val keys = _uiState.value.approvals.map { it.key }
        if (keys.isEmpty()) return
        _uiState.update { it.copy(confirmingBulk = DeckBulk(keys, allow)) }
    }

    fun dismissBulk() = _uiState.update { it.copy(confirmingBulk = null) }

    fun confirmBulk() {
        val bulk = _uiState.value.confirmingBulk ?: return
        _uiState.update { it.copy(confirmingBulk = null) }
        viewModelScope.launch {
            val notice =
                runBulkDecisions(pending, bulk.keys, bulk.allow, inFlight) { key, choice ->
                    runDecision(key, choice)
                }
            _uiState.update { it.copy(notice = notice) }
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
        if (row.canStop) _uiState.update { it.copy(confirmingStop = row) }
    }

    fun dismissStop() = _uiState.update { it.copy(confirmingStop = null) }

    fun confirmStop() {
        val row = _uiState.value.confirmingStop ?: return
        _uiState.update { it.copy(confirmingStop = null) }
        val runtimeId = row.runtimeId ?: return
        val sent = interruptTurn(runtimeId)
        _uiState.update { it.copy(notice = if (sent) DeckNotice.Stopped else DeckNotice.StopFailed) }
    }

    fun openChat(storedSessionId: String?) {
        if (storedSessionId != null) NavigationController.openChatSession(storedSessionId)
    }

    fun consumeNotice() = _uiState.update { it.copy(notice = null) }
}

private suspend fun recentSessions(): List<SessionInfo> =
    ApiClient.hermesApi
        .getSessions(limit = 100, order = "recent")
        .body()
        ?.sessions
        .orEmpty()

private fun interruptSession(runtimeId: String): Boolean =
    runCatching {
        HermesWsClient.send(RpcMethods.SESSION_INTERRUPT, SessionInterruptParams(runtimeId))
        true
    }.getOrDefault(false)
