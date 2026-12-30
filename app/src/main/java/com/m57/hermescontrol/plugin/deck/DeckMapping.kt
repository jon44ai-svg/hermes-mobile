package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.notification.RequestNotice
import com.m57.hermescontrol.notification.RequestNoticeKind

internal fun approvalCards(requests: List<RequestNotice>): List<DeckApprovalCard> =
    requests
        .filter { it.kind == RequestNoticeKind.APPROVAL && it.answerable }
        .map { notice ->
            DeckApprovalCard(
                key = notice.key,
                title = null,
                kind = notice.approvalKind.wire,
                summary = notice.command ?: notice.preview.orEmpty(),
                detail = notice.description,
                risk = notice.risk,
                canAllowOnce = notice.canApproveOnce,
                canDeny = notice.canDeny,
                storedSessionId = null,
            )
        }

internal fun promptCards(requests: List<RequestNotice>): List<DeckPromptCard> =
    requests
        .filter { it.kind == RequestNoticeKind.CLARIFY || it.kind == RequestNoticeKind.CREDENTIAL }
        .map { notice ->
            DeckPromptCard(
                key = notice.key,
                title = null,
                credential = notice.kind == RequestNoticeKind.CREDENTIAL,
                storedSessionId = null,
            )
        }
