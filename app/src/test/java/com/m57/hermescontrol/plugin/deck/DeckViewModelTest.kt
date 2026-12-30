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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeckViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val pending = FakePending()
    private val interrupts = mutableListOf<String>()

    private class FakePending : PendingRequestSource {
        val state = MutableStateFlow<List<RequestNotice>>(emptyList())
        override val requests: StateFlow<List<RequestNotice>> = state.asStateFlow()
        val decisions = mutableListOf<Pair<String, String>>()
        val outcomes = ArrayDeque<ApprovalActionOutcome>()
        var outcome: ApprovalActionOutcome = ApprovalActionOutcome.SENT

        override suspend fun decide(
            key: String,
            choice: String,
            appLocked: Boolean,
        ): ApprovalActionOutcome {
            decisions += key to choice
            val result = outcomes.removeFirstOrNull() ?: outcome
            if (result == ApprovalActionOutcome.SENT || result == ApprovalActionOutcome.RESOLVED) {
                state.value = state.value.filterNot { it.key == key }
            }
            return result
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

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun notice(
        id: String,
        session: String,
        command: String = "rm -rf build",
    ) = RequestNotice(
        kind = RequestNoticeKind.APPROVAL,
        serverRequestId = id,
        legacyRequestId = null,
        sessionId = session,
        scopeId = "scope-a",
        preview = command,
        canApproveOnce = true,
        canDeny = true,
        command = command,
        description = "Remove build output",
    )

    private fun noticeKey(id: String) = "srv:scope-a:$id"

    private fun viewModel(live: SessionLiveStatusSource = FakeLive()) =
        DeckViewModel(
            pending = pending,
            liveSource = live,
            listSubagents = { null },
            loadRecentSessions = { emptyList() },
            interruptTurn = { id ->
                interrupts += id
                true
            },
            reconcile = {},
            marksFlow = MutableStateFlow(emptyMap()),
            scopeKey = { "scope-key" },
        )

    @Test
    fun `approval card maps runtime session to stored id and title`() {
        pending.state.value = listOf(notice("srq-1", "rt-1"))
        val snapshot =
            LiveSessionSnapshot(
                statusByStoredId = mapOf("stored-1" to SessionLiveStatus.WAITING),
                storedIdByRuntimeId = mapOf("rt-1" to "stored-1"),
                sessionsByStoredId = mapOf("stored-1" to ActiveSessionSummary(runtimeId = "rt-1", title = "Fix tests")),
            )
        val vm = viewModel(FakeLive(snapshot))
        dispatcher.scheduler.advanceUntilIdle()

        val card =
            vm.uiState.value.approvals
                .single()
        assertEquals("Fix tests", card.title)
        assertEquals("stored-1", card.storedSessionId)
        assertEquals("rm -rf build", card.summary)
        assertEquals("Remove build output", card.detail)
    }

    @Test
    fun `allow once removes the card and sends once`() {
        pending.state.value = listOf(notice("srq-2", "rt-1"))
        val vm = viewModel()
        dispatcher.scheduler.advanceUntilIdle()

        vm.decide(
            vm.uiState.value.approvals
                .single(),
            DeckChoice.ALLOW_ONCE,
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(noticeKey("srq-2") to "once"), pending.decisions)
        assertTrue(
            vm.uiState.value.approvals
                .isEmpty(),
        )
        assertEquals(DeckNotice.AllowedOnce, vm.uiState.value.notice)
    }

    @Test
    fun `deny sends deny and failure keeps the card`() {
        pending.state.value = listOf(notice("srq-3", "rt-1"))
        pending.outcome = ApprovalActionOutcome.FAILED
        val vm = viewModel()
        dispatcher.scheduler.advanceUntilIdle()

        vm.decide(
            vm.uiState.value.approvals
                .single(),
            DeckChoice.DENY,
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(noticeKey("srq-3") to "deny"), pending.decisions)
        assertEquals(1, vm.uiState.value.approvals.size)
        assertEquals(DeckNotice.NotSent, vm.uiState.value.notice)
    }

    @Test
    fun `bulk answers in order with once and stops when the socket drops`() {
        pending.state.value = listOf(notice("srq-a", "rt-1"), notice("srq-b", "rt-2"))
        pending.outcomes.add(ApprovalActionOutcome.SENT)
        pending.outcomes.add(ApprovalActionOutcome.DISCONNECTED)
        val vm = viewModel()
        dispatcher.scheduler.advanceUntilIdle()

        vm.askBulk(allow = true)
        vm.confirmBulk()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf(noticeKey("srq-a") to "once", noticeKey("srq-b") to "once"), pending.decisions)
        assertEquals(1, vm.uiState.value.approvals.size)
        assertEquals(DeckNotice.NotSent, vm.uiState.value.notice)
    }

    @Test
    fun `stop turn requires confirmation and interrupts the runtime id`() {
        val snapshot =
            LiveSessionSnapshot(
                statusByStoredId = mapOf("stored-1" to SessionLiveStatus.WORKING),
                storedIdByRuntimeId = mapOf("rt-1" to "stored-1"),
                sessionsByStoredId = mapOf("stored-1" to ActiveSessionSummary(runtimeId = "rt-1", title = "Run tests")),
            )
        val vm = viewModel(FakeLive(snapshot))
        dispatcher.scheduler.advanceUntilIdle()

        val row =
            vm.uiState.value.working
                .single()
        assertTrue(row.canStop)
        vm.askStop(row)
        assertTrue(interrupts.isEmpty())
        vm.confirmStop()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("rt-1"), interrupts)
        assertEquals(DeckNotice.Stopped, vm.uiState.value.notice)
    }
}
