package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.data.attention.PendingRequestSource
import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.RequestNotice
import com.m57.hermescontrol.notification.RequestNoticeKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    @Test
    fun `approval card carries command, description and choice flags`() {
        pending.state.value = listOf(notice("srq-1", "rt-1"))
        val vm = DeckViewModel(pending = pending)
        dispatcher.scheduler.advanceUntilIdle()

        val card =
            vm.uiState.value.approvals
                .single()
        assertEquals("rm -rf build", card.summary)
        assertEquals("Remove build output", card.detail)
        assertTrue(card.canAllowOnce)
        assertTrue(card.canDeny)
        assertEquals(null, card.storedSessionId)
    }

    @Test
    fun `allow once removes the card and sends once`() {
        pending.state.value = listOf(notice("srq-2", "rt-1"))
        val vm = DeckViewModel(pending = pending)
        dispatcher.scheduler.advanceUntilIdle()

        vm.decide(
            vm.uiState.value.approvals
                .single(),
            DeckChoice.ALLOW_ONCE,
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("srq-2" to "once"), pending.decisions)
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
        val vm = DeckViewModel(pending = pending)
        dispatcher.scheduler.advanceUntilIdle()

        vm.decide(
            vm.uiState.value.approvals
                .single(),
            DeckChoice.DENY,
        )
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("srq-3" to "deny"), pending.decisions)
        assertEquals(1, vm.uiState.value.approvals.size)
        assertEquals(DeckNotice.NotSent, vm.uiState.value.notice)
    }

    @Test
    fun `bulk answers in order with once and stops when the socket drops`() {
        pending.state.value = listOf(notice("srq-a", "rt-1"), notice("srq-b", "rt-2"))
        pending.outcomes.add(ApprovalActionOutcome.SENT)
        pending.outcomes.add(ApprovalActionOutcome.DISCONNECTED)
        val vm = DeckViewModel(pending = pending)
        dispatcher.scheduler.advanceUntilIdle()

        vm.askBulk(allow = true)
        vm.confirmBulk()
        dispatcher.scheduler.advanceUntilIdle()

        assertEquals(listOf("srq-a" to "once", "srq-b" to "once"), pending.decisions)
        assertEquals(1, vm.uiState.value.approvals.size)
        assertEquals(DeckNotice.NotSent, vm.uiState.value.notice)
    }
}
