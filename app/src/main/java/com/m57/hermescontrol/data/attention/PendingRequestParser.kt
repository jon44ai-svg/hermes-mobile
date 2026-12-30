package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.data.ws.parseApprovalKindFields
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Convert a backend approval map (snake_case, from `approval.pending` or
 * `session.info` `pending_approval`) into a typed event. Mirrors
 * the live event parser defaults so replay and live paths agree.
 */
internal fun parseApprovalMap(
    map: Map<*, *>,
    sessionId: String?,
): WsEvent.ApprovalRequest? {
    val fields = plainValues(map)
    val kindFields = parseApprovalKindFields(fields) ?: return null

    val patternKeys = (fields["pattern_keys"] as? List<*>)?.filterIsInstance<String>()
    val rawChoices = (fields["choices"] as? List<*>)?.filterIsInstance<String>()
    val allowPermanent = fields["allow_permanent"] as? Boolean
    val allowSession = fields["allow_session"] as? Boolean
    val smartDenied = fields["smart_denied"] as? Boolean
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
        command = fields["command"] as? String,
        description = fields["description"] as? String,
        patternKeys = patternKeys,
        sessionId = sessionId,
        requestId = (fields["request_id"] as? String) ?: (fields["prompt_id"] as? String),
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

/**
 * Backend JSON arrives as a decoded Kotlin map on the live event path and as a
 * `JsonObject` map on the `approval.pending` replay path. Unwrap the JSON values
 * so both paths read the same strings, booleans and lists.
 */
private fun plainValues(map: Map<*, *>): Map<String, Any?> =
    map.entries.associate { (key, value) -> key.toString() to unwrapJson(value) }

private fun unwrapJson(value: Any?): Any? =
    when (value) {
        is JsonPrimitive ->
            if (value.isString) {
                value.contentOrNull
            } else {
                value.booleanOrNull ?: value.longOrNull ?: value.doubleOrNull ?: value.contentOrNull
            }

        is JsonArray -> value.map(::unwrapJson)
        is JsonObject -> value.mapValues { (_, item) -> unwrapJson(item) }
        else -> value
    }
