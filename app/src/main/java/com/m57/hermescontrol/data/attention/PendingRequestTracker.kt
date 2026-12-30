package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.requestNoticeFor

/**
 * Feeds the cross-session pending-request registry from the broadcast WS event stream.
 *
 * Modern server requests (approval, clarify, credential) and legacy approval events become rows.
 * Legacy clarify/sudo/secret/vault prompts without a typed approval payload are not invented as
 * rows; their session still shows as WAITING* in the deck's Working section and opens its chat.
 */
internal class PendingRequestTracker(
    private val notices: PendingRequestNotices,
    private val currentScopeId: () -> String?,
    private val currentGeneration: () -> Int,
) {
    fun onEvent(event: WsEvent) {
        val scopeId = currentScopeId() ?: return
        when (event) {
            is WsEvent.ServerRequest -> {
                val notice = requestNoticeFor(event, scopeId) ?: return
                notices.register(notice, currentGeneration())
            }

            is WsEvent.ApprovalRequest -> {
                val notice = requestNoticeFor(event, scopeId) ?: return
                notices.register(notice, currentGeneration())
            }

            is WsEvent.ServerRequestCancelled -> {
                notices.closeServerRequest(event.id, scopeId)
            }

            is WsEvent.SessionReclaimed -> {
                // Rows die with the runtime session; the stored session survives.
                event.sessionId?.let { notices.closeForSession(it, scopeId) }
            }

            else -> {
                Unit
            }
        }
    }
}
