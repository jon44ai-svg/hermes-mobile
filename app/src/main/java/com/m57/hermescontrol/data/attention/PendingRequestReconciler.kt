package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.local.AuthManager
import com.m57.hermescontrol.data.ws.HermesWsClient
import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.data.ws.contract.ApprovalPendingParams
import com.m57.hermescontrol.data.ws.contract.RpcMethods
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.requestNoticeFor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * On-demand gap filler: asks `approval.pending` for waiting sessions that have no known row (e.g.
 * a prompt raised before this process started). Read-only queue replay; failures stay silent.
 */
internal object PendingRequestReconciler {
    private const val MAX_SESSIONS = 5

    suspend fun reconcile(
        runtimeSessionIds: List<String>,
        notices: PendingRequestNotices = PendingRequestHub.notices,
        scopeId: String? = PendingRequestHub.scopeKey(AuthManager.currentDataScope()),
        generation: Int = HermesWsClient.connectionGeneration,
        call: suspend (String) -> JsonElement = { sessionId ->
            HermesWsClient.call(
                RpcMethods.APPROVAL_PENDING,
                ApprovalPendingParams(sessionId),
                suppressErrorEvent = true,
            )
        },
    ) {
        val scope = scopeId ?: return
        runtimeSessionIds.distinct().filter { it.isNotBlank() }.take(MAX_SESSIONS).forEach { sessionId ->
            val raw =
                try {
                    call(sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@forEach
                }
            approvalsFrom(raw).forEach { entry ->
                val event: WsEvent.ApprovalRequest = parseApprovalMap(entry, sessionId) ?: return@forEach
                // Without a request identity an answer could hit the wrong prompt.
                if (event.requestId == null) return@forEach
                requestNoticeFor(event, scope)?.let { notices.register(it, generation) }
            }
        }
    }

    private fun approvalsFrom(raw: JsonElement): List<JsonObject> {
        val obj = raw as? JsonObject ?: return emptyList()
        return (obj["approvals"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }
}
