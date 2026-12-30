package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.data.model.ActiveSessionSummary
import com.m57.hermescontrol.data.model.LiveWorkCounts
import com.m57.hermescontrol.data.model.SessionLiveStatus
import com.m57.hermescontrol.notification.RequestNotice
import com.m57.hermescontrol.notification.RequestNoticeKind
import com.m57.hermescontrol.ui.sessions.SessionLiveTrackingState

internal fun titleFor(
    storedId: String?,
    active: Map<String, ActiveSessionSummary>,
    extraTitles: Map<String, String>,
): String? = storedId?.let { active[it]?.title ?: extraTitles[it] }

internal fun storedIdFor(
    sessionId: String?,
    active: Map<String, ActiveSessionSummary>,
    live: SessionLiveTrackingState,
    extraTitles: Map<String, String>,
): String? {
    val id = sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (id in active || id in extraTitles || live.liveStatuses.containsKey(id)) return id
    return live.storedIdByRuntimeId[id] ?: active.entries.firstOrNull { it.value.runtimeId == id }?.key
}

internal fun approvalCards(
    requests: List<RequestNotice>,
    active: Map<String, ActiveSessionSummary>,
    live: SessionLiveTrackingState,
    extraTitles: Map<String, String>,
): List<DeckApprovalCard> =
    requests
        .filter { it.kind == RequestNoticeKind.APPROVAL && it.answerable }
        .map { notice ->
            val stored = storedIdFor(notice.sessionId, active, live, extraTitles)
            DeckApprovalCard(
                key = notice.key,
                title = titleFor(stored, active, extraTitles),
                kind = notice.approvalKind.wire,
                summary = notice.command ?: notice.preview.orEmpty(),
                detail = notice.description,
                risk = notice.risk,
                canAllowOnce = notice.canApproveOnce,
                canDeny = notice.canDeny,
                storedSessionId = stored,
            )
        }

internal fun promptCards(
    requests: List<RequestNotice>,
    active: Map<String, ActiveSessionSummary>,
    live: SessionLiveTrackingState,
    extraTitles: Map<String, String>,
): List<DeckPromptCard> =
    requests
        .filter { it.kind == RequestNoticeKind.CLARIFY || it.kind == RequestNoticeKind.CREDENTIAL }
        .map { notice ->
            val stored = storedIdFor(notice.sessionId, active, live, extraTitles)
            DeckPromptCard(
                key = notice.key,
                title = titleFor(stored, active, extraTitles),
                credential = notice.kind == RequestNoticeKind.CREDENTIAL,
                storedSessionId = stored,
            )
        }

internal fun liveRows(
    live: SessionLiveTrackingState,
    active: Map<String, ActiveSessionSummary>,
    roster: Map<String, LiveWorkCounts>,
    extraTitles: Map<String, String>,
    expanded: Set<String>,
    agentRows: Map<String, List<DeckSubagentRow>>,
    agentsUnavailable: Set<String>,
): List<DeckSessionRow> =
    live.liveStatuses
        .mapNotNull { (storedId, status) ->
            if (status != SessionLiveStatus.WORKING && !status.isWaiting) return@mapNotNull null
            val counts = roster[storedId]
            val runtimeId =
                active[storedId]?.runtimeId
                    ?: live.storedIdByRuntimeId.entries
                        .firstOrNull { it.value == storedId }
                        ?.key
            DeckSessionRow(
                storedSessionId = storedId,
                runtimeId = runtimeId,
                title = titleFor(storedId, active, extraTitles),
                status = status,
                subagents = counts?.subagents ?: 0,
                background = counts?.background ?: 0,
                expanded = storedId in expanded,
                agentRows = agentRows[storedId].orEmpty(),
                agentsUnavailable = storedId in agentsUnavailable,
                canStop = status == SessionLiveStatus.WORKING && runtimeId != null,
            )
        }.sortedWith(compareBy<DeckSessionRow> { urgency(it.status) }.thenBy { it.title.orEmpty() })

internal fun finishedRows(
    marks: Map<String, SessionLiveStatus>,
    live: SessionLiveTrackingState,
    active: Map<String, ActiveSessionSummary>,
    extraTitles: Map<String, String>,
): List<DeckFinishedRow> =
    marks.entries
        .filter { (id, mark) ->
            (mark == SessionLiveStatus.DONE || mark == SessionLiveStatus.FAILED) &&
                live.liveStatuses[id]?.let { it == SessionLiveStatus.WORKING || it.isWaiting } != true
        }.map { DeckFinishedRow(it.key, titleFor(it.key, active, extraTitles), it.value == SessionLiveStatus.FAILED) }
        .sortedBy { it.title.orEmpty() }
        .take(10)

private fun urgency(status: SessionLiveStatus): Int =
    when (status) {
        SessionLiveStatus.WAITING_APPROVAL -> 0
        SessionLiveStatus.WAITING_CLARIFY -> 1
        SessionLiveStatus.WAITING -> 2
        else -> 3
    }
