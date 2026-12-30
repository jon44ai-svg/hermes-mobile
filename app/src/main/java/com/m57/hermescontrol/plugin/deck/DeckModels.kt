package com.m57.hermescontrol.plugin.deck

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

internal data class DeckUiState(
    val approvals: List<DeckApprovalCard> = emptyList(),
    val prompts: List<DeckPromptCard> = emptyList(),
    val inFlight: Set<String> = emptySet(),
    val confirmingBulk: DeckBulk? = null,
    val notice: DeckNotice? = null,
)
