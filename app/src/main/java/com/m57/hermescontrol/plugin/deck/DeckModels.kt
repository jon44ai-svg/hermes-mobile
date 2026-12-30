package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.data.model.SessionLiveStatus

internal enum class DeckChoice { ALLOW_ONCE, DENY }

internal sealed interface DeckNotice {
    data object AllowedOnce : DeckNotice

    data object Denied : DeckNotice

    data object Stale : DeckNotice

    data object NotSent : DeckNotice

    data object Refused : DeckNotice

    data class Bulk(
        val done: Int,
        val left: Int,
        val allow: Boolean,
    ) : DeckNotice

    data object Stopped : DeckNotice

    data object StopFailed : DeckNotice
}

internal data class DeckBulk(
    val keys: List<String>,
    val allow: Boolean,
)

internal data class DeckApprovalCard(
    val key: String,
    val title: String?,
    /** `command`, `access` or `network` — the UI maps this to a localized chip. */
    val kind: String,
    val summary: String,
    val detail: String?,
    val risk: String?,
    val canAllowOnce: Boolean,
    val canDeny: Boolean,
    val storedSessionId: String?,
)

internal data class DeckPromptCard(
    val key: String,
    val title: String?,
    val credential: Boolean,
    val storedSessionId: String?,
)

internal data class DeckSubagentRow(
    val id: String,
    val goal: String?,
    val status: String?,
    val model: String?,
    val elapsedSeconds: Double?,
    val lastTool: String?,
    val toolCount: Int?,
    val depth: Int?,
)

internal data class DeckSessionRow(
    val storedSessionId: String,
    val runtimeId: String?,
    val title: String?,
    val status: SessionLiveStatus,
    val subagents: Int,
    val background: Int,
    val expanded: Boolean,
    val agentRows: List<DeckSubagentRow> = emptyList(),
    val agentsUnavailable: Boolean = false,
    val canStop: Boolean = false,
)

internal data class DeckFinishedRow(
    val storedSessionId: String,
    val title: String?,
    val failed: Boolean,
)

internal data class DeckUiState(
    val loading: Boolean = true,
    val loadError: Boolean = false,
    val connected: Boolean = true,
    val approvals: List<DeckApprovalCard> = emptyList(),
    val prompts: List<DeckPromptCard> = emptyList(),
    val working: List<DeckSessionRow> = emptyList(),
    val finished: List<DeckFinishedRow> = emptyList(),
    val inFlight: Set<String> = emptySet(),
    val confirmingBulk: DeckBulk? = null,
    val confirmingStop: DeckSessionRow? = null,
    val notice: DeckNotice? = null,
)
