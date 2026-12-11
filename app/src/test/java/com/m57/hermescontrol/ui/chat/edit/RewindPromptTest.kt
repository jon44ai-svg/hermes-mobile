package com.m57.hermescontrol.ui.chat.edit

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/** The authority rewrite is two writes; the second must bind the replacement row to the same anchor. */
class RewindPromptTest {
    private class RecordingTransport : RewindTransport {
        val submissions = mutableListOf<String?>()

        override val sessionAuthority: Boolean get() = true

        override fun canRewind(sessionId: String): Boolean = true

        override fun sendRewind(
            sessionId: String,
            targetRowId: Long,
            onSent: ((String) -> Unit)?,
        ): String = "rewind".also { onSent?.invoke(it) }

        override fun sendRewindPrompt(
            sessionId: String,
            text: String,
            targetRowId: Long,
            emptyCut: Boolean,
            onSent: ((String) -> Unit)?,
        ): String = error("the authority route never truncates a submit")

        override fun sendPrompt(
            sessionId: String,
            text: String,
            submissionId: String?,
            onSent: ((String) -> Unit)?,
        ): String =
            "prompt".also {
                submissions += submissionId
                onSent?.invoke(it)
            }

        override fun interrupt(sessionId: String) = Unit
    }

    @Test
    fun `the authority submit carries the anchor as its submission id`() =
        runBlocking {
            val transport = RecordingTransport()
            val acks = RewindAcks()
            val prompt = AuthorityRewindPrompt(transport, acks)
            val answer =
                launch {
                    while (!acks.handles("rewind")) yield()
                    acks.complete("rewind", RewindAck(accepted = true, notice = null))
                    while (!acks.handles("prompt")) yield()
                    acks.complete("prompt", RewindAck(accepted = true, notice = null))
                }

            val result = prompt.submit(RewindRequest("s", "anchor-1", 7, "new text", emptyCut = false))
            answer.join()

            assertEquals(RewindSubmit.Accepted(), result)
            assertEquals(listOf<String?>("anchor-1"), transport.submissions)
        }
}
