package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.ChatPersistenceRepository
import com.m57.hermescontrol.ui.chat.MessageRole
import com.m57.hermescontrol.ui.chat.fakes.FakeChatMessageDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
        var onInterrupt: (() -> Unit)? = null

        override val sessionAuthority: Boolean get() = false

        override fun canRewind(sessionId: String): Boolean = true

        override fun sendRewind(
            sessionId: String,
            targetRowId: Long,
            onSent: ((String) -> Unit)?,
        ): String = "rewind".also { sends++ }

        override fun sendRewindPrompt(
            sessionId: String,
            text: String,
            targetRowId: Long,
            emptyCut: Boolean,
            onSent: ((String) -> Unit)?,
        ): String = "submit".also { sends++ }

        override fun sendPrompt(
            sessionId: String,
            text: String,
            submissionId: String?,
            onSent: ((String) -> Unit)?,
        ): String = "prompt".also { sends++ }

        override fun interrupt(sessionId: String) {
            interrupts++
            onInterrupt?.invoke()
        }
    }

    /** The transcript is never touched on the guard paths, so its DAO must not be reachable. */
    private fun unusedTranscript(cuts: MutableList<ChatMessage>) =
        ChatTranscriptEditor(
            repo = ChatPersistenceRepository { error("no dao in a guard test") },
            ioDispatcher = Dispatchers.Unconfined,
            applyCut = { anchor, _ -> cuts += anchor },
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
    fun `a pending receipt makes a just-sent message editable`() {
        val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = {
                    EditSnapshot("s", "s", listOf(loose), busy = true, pendingSendIds = setOf(loose.id))
                },
                notice = { it.name },
            )

        assertTrue(delegate.canEdit(loose))
    }

    @Test
    fun `an unresolved row id refuses the rewrite without stopping the turn`() =
        runBlocking {
            val transport = FakeTransport()
            val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
            val delegate =
                ChatMessageEditDelegate(
                    transport = transport,
                    transcript = unusedTranscript(mutableListOf()),
                    snapshot = {
                        EditSnapshot("s", "s", listOf(loose), busy = true, pendingSendIds = setOf(loose.id))
                    },
                    notice = { it.name },
                    resolveRowId = { _, _ -> null },
                )

            val outcome = delegate.edit(loose, "new")

            assertEquals("NotSaved", (outcome as EditOutcome.Unavailable).notice)
            assertEquals(0, transport.interrupts)
            assertEquals(0, transport.sends)
        }

    @Test
    fun `a resolved row id stops the turn and binds the replacement row`() =
        runBlocking {
            val transport = FakeTransport()
            val cuts = mutableListOf<ChatMessage>()
            val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
            var busy = true
            transport.onInterrupt = { busy = false }
            val delegate =
                ChatMessageEditDelegate(
                    transport = transport,
                    transcript =
                        ChatTranscriptEditor(
                            repo = ChatPersistenceRepository(FakeChatMessageDao()),
                            ioDispatcher = Dispatchers.Unconfined,
                            applyCut = { anchor, _ -> cuts += anchor },
                        ),
                    snapshot = {
                        EditSnapshot("s", "s", listOf(loose), busy = busy, pendingSendIds = setOf(loose.id))
                    },
                    notice = { it.name },
                    settleTimeoutMs = 60L,
                    settlePollMs = 10L,
                    resolveRowId = { _, _ -> 77L },
                )

            val answer =
                launch {
                    while (!delegate.handles("submit")) yield()
                    assertTrue(
                        delegate.completeRequest(
                            "submit",
                            mapOf("status" to "streaming", "user_row_id" to 88L),
                        ),
                    )
                }
            val outcome = delegate.edit(loose, "new")
            answer.join()

            assertEquals(EditOutcome.Sent, outcome)
            assertEquals(1, transport.interrupts)
            assertEquals(1, transport.sends)
            assertEquals("new", cuts.single().content)
            assertEquals(88L, cuts.single().serverRowId)
        }

    @Test
    fun `an unsettled turn refuses the rewrite and sends nothing`() =
        runBlocking {
            val transport = FakeTransport()
            val cuts = mutableListOf<ChatMessage>()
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
    fun `a just-sent bubble stays editable after its receipt is gone`() {
        // Regression: the action keyed on a transient send receipt and vanished about a second after
        // sending. Addressability is resolved at commit, so the bubble stays offered.
        val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", "s", listOf(loose), busy = false) },
                notice = { it.name },
            )

        assertTrue(delegate.canEdit(loose))
    }

    @Test
    fun `a timeline marker is never editable`() {
        val marker =
            ChatMessage(
                id = "rest-s-5",
                role = MessageRole.USER,
                content = "switched model",
                displayKind = "model_switch",
            )
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", "s", listOf(marker), busy = false) },
                notice = { it.name },
            )

        assertFalse(delegate.canEdit(marker))
    }

    @Test
    fun `an assistant row is not a rewrite target`() {
        val reply = ChatMessage(id = "rest-s-6", role = MessageRole.ASSISTANT, content = "sure")
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", "s", listOf(reply), busy = false) },
                notice = { it.name },
            )

        assertFalse(delegate.canEdit(reply))
    }

    @Test
    fun `no live session means no edit`() {
        val loose = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi")
        val delegate =
            ChatMessageEditDelegate(
                transport = FakeTransport(),
                transcript = unusedTranscript(mutableListOf()),
                snapshot = { EditSnapshot("s", runtimeSessionId = null, listOf(loose), busy = false) },
                notice = { it.name },
            )

        assertFalse(delegate.canEdit(loose))
    }
}
