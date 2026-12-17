package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.data.model.SessionMessage
import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.MessageRole
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** The only bridge from an unreconciled bubble to its gateway row is an exact identity, never text. */
class EditRowResolverTest {
    private fun user(
        id: Int?,
        submission: String?,
        role: String = "user",
        displayKind: String? = null,
    ) = SessionMessage(
        id = id,
        role = role,
        display_kind = displayKind,
        display_metadata = submission?.let { JsonObject(mapOf("submission_id" to JsonPrimitive(it))) },
    )

    private fun anchor(id: String = "local-uuid") = ChatMessage(id = id, role = MessageRole.USER, content = "hi")

    @Test
    fun `a receipt row id wins over the canonical id`() {
        val message = ChatMessage(id = "rest-s-9", role = MessageRole.USER, content = "x", serverRowId = 12)

        assertEquals(12L, message.durableRowId())
    }

    @Test
    fun `a canonical id yields its row when the receipt is absent`() {
        val message = ChatMessage(id = "rest-s-9", role = MessageRole.USER, content = "x")

        assertEquals(9L, message.durableRowId())
    }

    @Test
    fun `a local uuid has no durable id`() {
        assertNull(anchor().durableRowId())
    }

    @Test
    fun `the live row is found by the submission id the merge aliased`() {
        val aliased = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi", serverRowId = 5)
        val messages = listOf(aliased)

        assertEquals(aliased, findLiveRow(messages, anchor()))
    }

    @Test
    fun `the live row is found by its canonical copy`() {
        val canonical = ChatMessage(id = "rest-s-9", role = MessageRole.USER, content = "hi")
        val stale = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi", restId = "rest-s-9")

        assertEquals(canonical, findLiveRow(listOf(canonical), stale))
    }

    @Test
    fun `a submission row is matched only for real user turns`() {
        val page =
            listOf(
                user(id = 4, submission = "other"),
                user(id = 7, submission = "local-uuid", role = "assistant"),
                user(id = 8, submission = "local-uuid", displayKind = "model_switch"),
                user(id = 9, submission = "local-uuid"),
            )

        assertEquals(9L, findSubmissionRow(page, "local-uuid"))
        assertNull(findSubmissionRow(page, ""))
        assertNull(findSubmissionRow(page, "missing"))
    }

    @Test
    fun `the newest row wins when a rewrite kept the submission id`() {
        val page =
            listOf(
                user(id = 31, submission = "local-uuid"),
                user(id = 12, submission = "local-uuid"),
            )

        assertEquals(31L, findSubmissionRow(page, "local-uuid"))
    }

    @Test
    fun `a known id resolves without reading the page`() =
        runBlocking {
            val resolver =
                EditRowResolver(
                    currentMessages = {
                        listOf(ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi", serverRowId = 7))
                    },
                    fetchLatestPage = { error("must not fetch when the id is known") },
                    bind = { _, _ -> fail("nothing to bind") },
                )

            assertEquals(7L, resolver.resolve(anchor()))
        }

    @Test
    fun `a scanned id is bound and returned`() =
        runBlocking {
            var bound: Pair<String, Long>? = null
            val resolver =
                EditRowResolver(
                    currentMessages = { listOf(anchor()) },
                    fetchLatestPage = { listOf(user(id = 21, submission = "local-uuid")) },
                    bind = { messageId, rowId -> bound = messageId to rowId },
                    attempts = 2,
                    pollMs = 0L,
                )

            assertEquals(21L, resolver.resolve(anchor()))
            assertEquals("local-uuid" to 21L, bound)
        }

    @Test
    fun `a forced replacement lookup ignores the stale id`() =
        runBlocking {
            val stale = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "hi", serverRowId = 7)
            val resolver =
                EditRowResolver(
                    currentMessages = { listOf(stale) },
                    fetchLatestPage = { listOf(user(id = 12, submission = "local-uuid")) },
                    bind = { _, _ -> },
                    attempts = 1,
                    pollMs = 0L,
                )

            assertEquals(7L, resolver.resolve(stale))
            assertEquals(12L, resolver.resolve(stale, forceLookup = true))
        }

    @Test
    fun `an absent row is retried within the budget and then given up`() =
        runBlocking {
            var fetches = 0
            val resolver =
                EditRowResolver(
                    currentMessages = { listOf(anchor()) },
                    fetchLatestPage = {
                        fetches++
                        listOf(user(id = 3, submission = "someone-else"))
                    },
                    bind = { _, _ -> fail("nothing to bind") },
                    attempts = 3,
                    pollMs = 0L,
                )

            assertNull(resolver.resolve(anchor()))
            assertEquals(3, fetches)
        }
}
