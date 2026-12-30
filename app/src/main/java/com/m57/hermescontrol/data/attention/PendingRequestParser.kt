package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.data.ws.parseApprovalKindFields

/**
 * Convert a backend approval map (snake_case, from `approval.pending` or
 * `session.info` `pending_approval`) into a typed event. Mirrors
 * the live event parser defaults so replay and live paths agree.
 */
internal fun parseApprovalMap(
    map: Map<*, *>,
    sessionId: String?,
): WsEvent.ApprovalRequest? {
    val kindFields = parseApprovalKindFields(map) ?: return null

    @Suppress("UNCHECKED_CAST")
    val patternKeys = (map["pattern_keys"] as? List<*>)?.filterIsInstance<String>()

    @Suppress("UNCHECKED_CAST")
    val rawChoices = (map["choices"] as? List<*>)?.filterIsInstance<String>()
    val allowPermanent = map["allow_permanent"] as? Boolean
    val allowSession = map["allow_session"] as? Boolean
    val smartDenied = map["smart_denied"] as? Boolean
    val choices =
        rawChoices ?: run {
            if (smartDenied == true) {
                listOf("once", "deny")
            } else {
                buildList {
                    add("once")
                    if (allowSession != false) {
                        add("session")
                        if (allowPermanent != false) add("always")
                    }
                    add("deny")
                }
            }
        }
    return WsEvent.ApprovalRequest(
        command = map["command"] as? String,
        description = map["description"] as? String,
        patternKeys = patternKeys,
        sessionId = sessionId,
        requestId = (map["request_id"] as? String) ?: (map["prompt_id"] as? String),
        serverRequestId = null,
        choices = choices,
        allowPermanent = allowPermanent,
        smartDenied = smartDenied,
        kind = kindFields.kind,
        path = kindFields.path,
        access = kindFields.access,
        host = kindFields.host,
        label = kindFields.label,
        risk = kindFields.risk,
    )
}
