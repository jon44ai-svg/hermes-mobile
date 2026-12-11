package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.ChatPersistenceRepository
import com.m57.hermescontrol.ui.chat.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The delegate's guard path around a live turn: the action must be offered while a reply streams
 * (that is when people reach for it), and a turn that will not stop must refuse without cutting.
 */
class EditDelegateGuardTest {
    private val message = ChatMessage(id = "rest-s-7", role = MessageRole.USER, content = "old")

    private class FakeTransport : RewindTransport {
        var interrupts = 0
        var sends = 0

        override val sessionAuthority: Boolean get() = false

        override fun canRewind(sessionId: String): Boolean = true

        override fun sendRewind(
            sessionId: String,
            targetRowId: Long,
            onSent: ((String) -> Unit)?,
        ): String {
            sends++
            return "rewind"
        }

        override fun sendRewindPrompt(
            sessionId: String,
            text: String,
            targetRowId: Long,
            emptyCut: Boolean,
            onSent: ((String) -> Unit)?,
        ): String {
            sends++
            return "submit"
        }

        override fun sendPrompt(
            sessionId: String,
            text: String,
            onSent: ((String) -> Unit)?,
        ): String {
            sends++
            return "prompt"
        }

        override fun interrupt(sessionId: String) {
            interrupts++
        }
    }

    /** The transcript is never touched on the guard paths, so its DAO must not be reachable. */
    private fun unusedTranscript(cuts: MutableList<String>) =
        ChatTranscriptEditor(
            repo = ChatPersistenceRepository { error("no dao in a guard test") },
            ioDispatcher = Dispatchers.Unconfined,
            applyCut = { anchorId, _, _ -> cuts += anchorId },
        )

    @Test
    fun `a streaming reply still offers the action`() {
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", "s", listOf(message), busy = true) },
                notice = { it.name },
            )

        assertTrue(delegate.canEdit(message))
    }

    @Test
    fun `an unsettled turn refuses the rewrite and sends nothing`() =
        runBlocking {
            val transport = FakeTransport()
            val cuts = mutableListOf<String>()
            val delegate =
                ChatMessageEditDelegate(
                    transport = transport,
                    transcript = unusedTranscript(cuts),
                    snapshot = { EditSnapshot("s", "s", listOf(message), busy = true) },
                    notice = { it.name },
                    settleTimeoutMs = 60L,
                    settlePollMs = 10L,
                )

            val outcome = delegate.edit(message, "new")

            assertEquals("Busy", (outcome as EditOutcome.Unavailable).notice)
            assertEquals(1, transport.interrupts)
            assertEquals(0, transport.sends)
            assertTrue(cuts.isEmpty())
        }

    @Test
    fun `a message without a durable row id cannot be edited`() {
        val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", "s", listOf(loose), busy = false) },
                notice = { it.name },
            )

        assertFalse(delegate.canEdit(loose))
    }
}
