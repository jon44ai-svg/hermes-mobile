package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.data.attention.PendingRequestSource
import com.m57.hermescontrol.notification.ApprovalActionOutcome

internal suspend fun runBulkDecisions(
    pending: PendingRequestSource,
    keys: List<String>,
    allow: Boolean,
    inFlight: Set<String>,
    decide: suspend (String, DeckChoice) -> ApprovalActionOutcome,
): DeckNotice {
    var done = 0
    var stopped = false
    for (key in keys) {
        if (pending.requests.value.none { it.key == key }) continue
        if (key in inFlight) continue
        val outcome = decide(key, if (allow) DeckChoice.ALLOW_ONCE else DeckChoice.DENY)
        when (outcome) {
            ApprovalActionOutcome.SENT, ApprovalActionOutcome.RESOLVED -> {
                done++
            }

            ApprovalActionOutcome.STALE, ApprovalActionOutcome.SCOPE_CHANGED -> {
                Unit
            }

            else -> {
                stopped = true
                break
            }
        }
    }
    val left = pending.requests.value.count { it.key in keys }
    return if (stopped && left > 0) {
        DeckNotice.NotSent
    } else {
        DeckNotice.Bulk(done = done, left = left, allow = allow)
    }
}

internal fun noticeFor(
    outcome: ApprovalActionOutcome,
    choice: DeckChoice,
): DeckNotice? =
    when (outcome) {
        ApprovalActionOutcome.SENT, ApprovalActionOutcome.RESOLVED -> {
            if (choice == DeckChoice.DENY) DeckNotice.Denied else DeckNotice.AllowedOnce
        }

        ApprovalActionOutcome.STALE, ApprovalActionOutcome.SCOPE_CHANGED -> {
            DeckNotice.Stale
        }

        ApprovalActionOutcome.DISCONNECTED, ApprovalActionOutcome.FAILED -> {
            DeckNotice.NotSent
        }

        ApprovalActionOutcome.REFUSED -> {
            DeckNotice.Refused
        }
    }
