package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.RequestNoticeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PendingRequestTrackerTest {
    private val notices = PendingRequestNotices()
    private val tracker = PendingRequestTracker(notices, { "scope-a" }, { 7 })

    private fun approval(
        id: String,
        session: String,
    ) = WsEvent.ServerRequest(
        id = id,
        method = "approval",
        params =
            mapOf(
                "session_id" to session,
                "command" to "rm -rf build",
                "description" to "Remove build output",
                "choices" to listOf("once", "always", "deny"),
            ),
    )

    @Test
    fun `approval registers once and a replay never duplicates`() {
        tracker.onEvent(approval("srq-1", "rt-1"))
        tracker.onEvent(approval("srq-1", "rt-1").copy(replayed = true))
        val open = notices.snapshot.value
        assertEquals(1, open.size)
        assertEquals("srq-1", open.single().serverRequestId)
        assertEquals("rm -rf build", open.single().command)
        assertEquals("Remove build output", open.single().description)
    }

    @Test
    fun `cancel closes only the matching request`() {
        tracker.onEvent(approval("srq-1", "rt-1"))
        tracker.onEvent(approval("srq-2", "rt-1"))
        tracker.onEvent(
            WsEvent.ServerRequestCancelled("srq-1", "approval", "timeout", sessionId = "rt-1"),
        )
        assertEquals(listOf("srq-2"), notices.snapshot.value.map { it.serverRequestId })
    }

    @Test
    fun `credential prompts keep a null preview and are not answerable`() {
        tracker.onEvent(
            WsEvent.ServerRequest("srq-3", "sudo", mapOf("session_id" to "rt-1", "prompt" to "secret")),
        )
        val row = notices.snapshot.value.single()
        assertEquals(RequestNoticeKind.CREDENTIAL, row.kind)
        assertEquals(null, row.preview)
        assertFalse(row.answerable)
    }

    @Test
    fun `reclaim closes rows for that runtime session`() {
        tracker.onEvent(approval("srq-4", "rt-9"))
        tracker.onEvent(WsEvent.SessionReclaimed("rt-9", "stored-9", "idle"))
        assertEquals(emptyList<String>(), notices.snapshot.value.map { it.serverRequestId })
    }

    @Test
    fun `clearOpen publishes an empty snapshot`() {
        tracker.onEvent(approval("srq-5", "rt-1"))
        notices.clearOpen()
        assertEquals(emptyList<String>(), notices.snapshot.value.map { it.serverRequestId })
    }
}
