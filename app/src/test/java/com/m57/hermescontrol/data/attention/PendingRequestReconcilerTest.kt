package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.notification.PendingRequestNotices
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRequestReconcilerTest {
    private fun pendingJson(vararg ids: String): JsonElement =
        buildJsonObject {
            put(
                "approvals",
                buildJsonArray {
                    ids.forEach { id ->
                        add(
                            buildJsonObject {
                                put("request_id", id)
                                put("command", "rm -rf build")
                                put("session_id", "rt-1")
                                put(
                                    "choices",
                                    buildJsonArray {
                                        add(JsonPrimitive("once"))
                                        add(JsonPrimitive("deny"))
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }

    @Test
    fun `parses every pending approval and dedupes on a second pass`() =
        runTest {
            val notices = PendingRequestNotices()
            val calls = mutableListOf<String>()
            val call: suspend (String) -> JsonElement = { id ->
                calls += id
                pendingJson("req-1", "req-2")
            }

            PendingRequestReconciler.reconcile(listOf("rt-1"), notices, "scope-a", 3, call)
            PendingRequestReconciler.reconcile(listOf("rt-1"), notices, "scope-a", 3, call)

            assertEquals(listOf("req-1", "req-2"), notices.snapshot.value.mapNotNull { it.legacyRequestId })
            assertEquals(listOf("rt-1", "rt-1"), calls)
        }

    @Test
    fun `failed reads stay silent and cap at five sessions`() =
        runTest {
            val notices = PendingRequestNotices()
            var calls = 0
            val call: suspend (String) -> JsonElement = {
                calls++
                error("offline")
            }

            PendingRequestReconciler.reconcile((1..9).map { "rt-$it" }, notices, "scope-a", 3, call)

            assertEquals(5, calls)
            assertTrue(notices.snapshot.value.isEmpty())
        }
}
