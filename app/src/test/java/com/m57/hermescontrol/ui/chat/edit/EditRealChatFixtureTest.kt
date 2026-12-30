package com.m57.hermescontrol.ui.chat.edit

import com.m57.hermescontrol.data.model.SessionMessage
import com.m57.hermescontrol.ui.chat.ChatMessage
import com.m57.hermescontrol.ui.chat.ChatPersistenceRepository
import com.m57.hermescontrol.ui.chat.MessageRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixtures sampled from the local gateway's `state.db` (see `edit_chat_fixtures.json`): the shapes
 * that actually occur — fresh desktop/mobile chats, timeline markers riding as `role=user` rows,
 * compacted histories, and legacy (runtime_revision 0) sessions with no submission metadata.
 */
class EditRealChatFixtureTest {
    private data class Row(
        val id: Int,
        val role: String,
        val displayKind: String?,
        val active: Int,
        val compacted: Int,
        val metaKeys: List<String>,
        val text: String?,
    ) {
        fun toSessionMessage(
            submissionId: String? = null,
            textOverride: String? = null,
        ): SessionMessage {
            val meta =
                submissionId?.let {
                    JsonObject(mapOf("submission_id" to JsonPrimitive(it)))
                }
            return SessionMessage(
                id = id,
                role = role,
                display_kind = displayKind,
                content = JsonPrimitive(textOverride ?: text.orEmpty()),
                display_metadata = meta,
            )
        }
    }

    private data class Session(
        val kind: String,
        val source: String,
        val runtimeRevision: Int,
        val markerKinds: List<String>,
        val rows: List<Row>,
    )

    private val sessions: List<Session> by lazy {
        val raw =
            javaClass.getResourceAsStream("/edit_chat_fixtures.json")!!.bufferedReader().readText()
        val root = Json.parseToJsonElement(raw).jsonObject
        root["sessions"]!!.jsonArray.map { element ->
            val session = element.jsonObject
            Session(
                kind = session["kind"]!!.jsonPrimitive.content,
                source = session["source"]!!.jsonPrimitive.content,
                runtimeRevision = session["runtime_revision"]!!.jsonPrimitive.int,
                markerKinds = session["marker_kinds"]!!.jsonArray.map { it.jsonPrimitive.content },
                rows =
                    session["rows"]!!.jsonArray.map { rowElement ->
                        val row = rowElement.jsonObject
                        Row(
                            id = row["id"]!!.jsonPrimitive.int,
                            role = row["role"]!!.jsonPrimitive.content,
                            displayKind =
                                row["display_kind"]
                                    ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
                                    ?.jsonPrimitive
                                    ?.content,
                            active = row["active"]!!.jsonPrimitive.int,
                            compacted = row["compacted"]!!.jsonPrimitive.int,
                            metaKeys = row["meta_keys"]!!.jsonArray.map { it.jsonPrimitive.content },
                            text =
                                row["text"]
                                    ?.takeIf { it !is kotlinx.serialization.json.JsonNull }
                                    ?.jsonPrimitive
                                    ?.content,
                        )
                    },
            )
        }
    }

    @Test
    fun `the sampled chats cover the shapes the gateway emits`() {
        assertEquals(
            setOf("fresh-authority", "markers-and-compaction", "compacted-history", "subagent-legacy", "kanban-legacy"),
            sessions.map { it.kind }.toSet(),
        )
        assertTrue("markers expected", sessions.any { it.markerKinds.isNotEmpty() })
        assertTrue("compacted rows expected", sessions.any { s -> s.rows.any { it.compacted == 1 } })
        assertTrue("legacy sessions expected", sessions.any { it.runtimeRevision == 0 })
        // Display markers ride on real rows: model switches on user rows, failed turns on assistant
        // rows, so the predicate has to exclude them by display_kind, not by role.
        val displayed = sessions.flatMap { it.rows }.filter { it.displayKind != null }
        assertTrue(
            "model switch rows expected",
            displayed.any { it.displayKind == "model_switch" && it.role == "user" },
        )
        assertTrue(
            "failed turn rows expected",
            displayed.any { it.displayKind == "failed_turn" && it.role == "assistant" },
        )
    }

    private class NoopTransport : RewindTransport {
        override val sessionAuthority: Boolean get() = false

        override fun canRewind(sessionId: String): Boolean = true

        override fun sendRewind(
            sessionId: String,
            targetRowId: Long,
            onSent: ((String) -> Unit)?,
        ): String = "rewind"

        override fun sendRewindPrompt(
            sessionId: String,
            text: String,
            targetRowId: Long,
            emptyCut: Boolean,
            onSent: ((String) -> Unit)?,
        ): String = "submit"

        override fun sendPrompt(
            sessionId: String,
            text: String,
            submissionId: String?,
            onSent: ((String) -> Unit)?,
        ): String = "prompt"

        override fun interrupt(sessionId: String) = Unit
    }

    private fun delegateFor(bubble: ChatMessage) =
        ChatMessageEditDelegate(
            transport = NoopTransport(),
            transcript =
                ChatTranscriptEditor(
                    repo = ChatPersistenceRepository { error("no dao in a visibility test") },
                    ioDispatcher = Dispatchers.Unconfined,
                    applyCut = { _, _ -> },
                ),
            snapshot = { EditSnapshot("s", "runtime-s", listOf(bubble), busy = false) },
            notice = { it.name },
        )

    @Test
    fun `a freshly sent turn stays editable before it has any row id`() {
        val fresh = sessions.first { it.kind == "fresh-authority" }
        val turn = fresh.rows.first { it.role == "user" && it.displayKind == null && it.text != null }
        val bubble = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = turn.text!!)

        assertTrue(delegateFor(bubble).canEdit(bubble))
    }

    @Test
    fun `a real timeline marker from a sampled chat is not editable`() {
        val marker =
            sessions
                .flatMap { it.rows }
                .first { it.displayKind != null }
        val bubble =
            ChatMessage(
                id = "rest-s-${marker.id}",
                role = MessageRole.USER,
                content = "marker",
                displayKind = marker.displayKind,
            )

        assertTrue(!delegateFor(bubble).canEdit(bubble))
    }

    @Test
    fun `every sampled user turn resolves by its text on a legacy page`() {
        for (session in sessions) {
            val page = session.rows.map { it.toSessionMessage() }
            session.rows
                .filter { it.role == "user" && it.displayKind == null && it.text != null }
                .forEach { row ->
                    assertEquals(
                        "${session.kind} row ${row.id}",
                        row.id.toLong(),
                        findContentRow(page, row.text!!),
                    )
                }
        }
    }

    @Test
    fun `a marker with the same text never shadows the real turn`() {
        val real =
            Row(
                id = 40,
                role = "user",
                displayKind = null,
                active = 1,
                compacted = 0,
                metaKeys = emptyList(),
                text = "same",
            )
        val marker =
            Row(
                id = 41,
                role = "user",
                displayKind = "model_switch",
                active = 1,
                compacted = 0,
                metaKeys = emptyList(),
                text = "same",
            )

        assertEquals(40L, findContentRow(listOf(marker.toSessionMessage(), real.toSessionMessage()), "same"))
        assertNull(findSubmissionRow(listOf(marker.toSessionMessage("sub-1")), "sub-1"))
    }

    @Test
    fun `a rewind replacement wins over the archived row it replaced`() {
        val archived =
            Row(
                id = 12,
                role = "user",
                displayKind = null,
                active = 0,
                compacted = 0,
                metaKeys = emptyList(),
                text = "edited",
            )
        val live =
            Row(
                id = 31,
                role = "user",
                displayKind = null,
                active = 1,
                compacted = 0,
                metaKeys = emptyList(),
                text = "edited",
            )
        val page =
            listOf(archived.toSessionMessage(submissionId = "sub-1"), live.toSessionMessage(submissionId = "sub-1"))

        assertEquals(31L, findContentRow(page, "edited"))
        assertEquals(31L, findSubmissionRow(page, "sub-1"))
    }

    @Test
    fun `an authority row carrying the submission id resolves without reading the text`() =
        runBlocking {
            val session = sessions.first { it.kind == "markers-and-compaction" }
            val turn = session.rows.first { it.role == "user" && it.displayKind == null && it.text != null }
            val anchor = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = "different text")
            var bound: Pair<String, Long>? = null
            val resolver =
                EditRowResolver(
                    currentMessages = { listOf(anchor) },
                    fetchLatestPage = {
                        session.rows.map { row ->
                            row.toSessionMessage(submissionId = if (row.id == turn.id) "local-uuid" else null)
                        }
                    },
                    bind = { messageId, rowId -> bound = messageId to rowId },
                    attempts = 1,
                    pollMs = 0L,
                )

            assertEquals(turn.id.toLong(), resolver.resolve(anchor))
            assertEquals("local-uuid" to turn.id.toLong(), bound)
        }

    @Test
    fun `a just-sent bubble on a legacy gateway resolves and binds its row`() =
        runBlocking {
            val legacy = sessions.first { it.kind == "kanban-legacy" }
            val turn = legacy.rows.first { it.role == "user" && it.displayKind == null && it.text != null }
            val anchor = ChatMessage(id = "local-uuid", role = MessageRole.USER, content = turn.text!!)
            var bound: Pair<String, Long>? = null
            val resolver =
                EditRowResolver(
                    currentMessages = { listOf(anchor) },
                    fetchLatestPage = { legacy.rows.map { it.toSessionMessage() } },
                    bind = { messageId, rowId -> bound = messageId to rowId },
                    attempts = 1,
                    pollMs = 0L,
                )

            assertEquals(turn.id.toLong(), resolver.resolve(anchor))
            assertEquals("local-uuid" to turn.id.toLong(), bound)
        }

    @Test
    fun `a legacy row matches the rendered text, not its model-facing scaffolding`() {
        val row =
            SessionMessage(
                id = 77,
                role = "user",
                content = JsonPrimitive("model-facing scaffolding"),
                display_content = JsonPrimitive("what the user typed"),
            )

        assertEquals(77L, findContentRow(listOf(row), "what the user typed"))
        assertNull(findContentRow(listOf(row), "model-facing scaffolding"))
    }
}
