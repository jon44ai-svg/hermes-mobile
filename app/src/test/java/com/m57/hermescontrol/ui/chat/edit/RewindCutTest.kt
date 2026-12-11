package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.MessageRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cut boundary and the ack bridge: the two places an edit can silently lose a message. */
class RewindCutTest {
    private fun message(
        id: String,
        role: MessageRole,
        text: String = id,
    ) = ChatMessage(id = id, role = role, content = text)

    @Test
    fun `the anchor keeps its identity and takes the new text`() {
        val messages =
            listOf(
                message("u1", MessageRole.USER),
                message("a1", MessageRole.ASSISTANT),
                message("u2", MessageRole.USER),
                message("a2", MessageRole.ASSISTANT),
            )

        val plan = planCut("u2", "edited", messages)

        assertEquals(listOf("u1", "a1", "u2"), plan?.kept?.map { it.id })
        assertEquals("edited", plan?.kept?.last()?.content)
        assertEquals(listOf("a2"), plan?.dropped?.map { it.id })
    }

    @Test
    fun `everything after the anchor goes, including tool rows`() {
        val messages =
            listOf(
                message("u1", MessageRole.USER),
                message("t1", MessageRole.ASSISTANT),
                message("a1", MessageRole.ASSISTANT),
            )

        val plan = planCut("u1", "again", messages)

        assertEquals(1, plan?.kept?.size ?: -1)
        assertEquals(listOf("t1", "a1"), plan?.dropped?.map { it.id })
    }

    @Test
    fun `an unknown anchor is not a cut`() {
        val messages = listOf(message("u1", MessageRole.USER))

        assertNull(planCut("u9", "x", messages))
    }

    @Test
    fun `a rewrite takes the replacement row id`() {
        val anchor =
            ChatMessage(
                id = "u1",
                role = MessageRole.USER,
                content = "old",
                restId = "rest-s-7",
                serverRowId = 7,
            )

        val plan = planCut("u1", "edited", listOf(anchor), replacementRowId = 42)

        assertEquals(42L, plan?.anchor?.serverRowId)
        assertNull(plan?.anchor?.restId)
        assertEquals("edited", plan?.anchor?.content)
    }

    @Test
    fun `an unnamed replacement clears the archived identity`() {
        val anchor =
            ChatMessage(
                id = "u1",
                role = MessageRole.USER,
                content = "old",
                restId = "rest-s-7",
                serverRowId = 7,
            )

        val plan = planCut("u1", "edited", listOf(anchor), replacementRowId = null)

        assertNull(plan?.anchor?.serverRowId)
        assertNull(plan?.anchor?.restId)
        assertEquals("u1", plan?.anchor?.submissionId)
    }

    @Test
    fun `an ack that lands before the sender waits is still delivered`() =
        runBlocking {
            val acks = RewindAcks()
            acks.open("r1")

            assertTrue(acks.handles("r1"))
            assertTrue(acks.complete("r1", RewindAck(accepted = true, notice = null)))
            assertEquals(RewindAck(accepted = true, notice = null), acks.await("r1"))
        }

    @Test
    fun `a refusal carries the gateway's own sentence`() =
        runBlocking {
            val acks = RewindAcks()
            acks.open("r2")
            acks.complete("r2", RewindAck(accepted = false, notice = "compacted: this message was summarized"))

            val ack = acks.await("r2")

            assertFalse(ack!!.accepted)
            assertEquals("compacted: this message was summarized", ack.notice)
        }

    @Test
    fun `an id this bridge never opened is not a rewind`() {
        val acks = RewindAcks()

        assertFalse(acks.handles("other"))
        assertFalse(acks.complete("other", RewindAck(true, null)))
    }
}
