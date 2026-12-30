package com.m57.hermescontrol.plugin.deck

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m57.hermescontrol.NavigationController
import com.m57.hermescontrol.data.attention.PendingRequestHub
import com.m57.hermescontrol.data.attention.PendingRequestSource
import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.profilelock.ProfileLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class DeckViewModel(
    private val pending: PendingRequestSource = PendingRequestHub,
) : ViewModel() {
    private val _uiState = MutableStateFlow(DeckUiState())
    val uiState: StateFlow<DeckUiState> = _uiState.asStateFlow()

    private var inFlight: Set<String> = emptySet()

    init {
        viewModelScope.launch { pending.requests.collect { publish() } }
    }

    private fun publish() {
        val requests = pending.requests.value
        val approvals = approvalCards(requests)
        val prompts = promptCards(requests)
        val approvalKeys = approvals.map { it.key }.toSet()
        _uiState.update { current ->
            current.copy(
                approvals = approvals,
                prompts = prompts,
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

    fun openChat(storedSessionId: String?) {
        if (storedSessionId != null) NavigationController.openChatSession(storedSessionId)
    }

    fun consumeNotice() = _uiState.update { it.copy(notice = null) }
}
