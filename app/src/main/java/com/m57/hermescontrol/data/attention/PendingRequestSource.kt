package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.RequestNotice
import kotlinx.coroutines.flow.StateFlow

/** Read/answer seam for the deck, so its view model is testable without WebSocket singletons. */
internal interface PendingRequestSource {
    val requests: StateFlow<List<RequestNotice>>

    suspend fun decide(
        key: String,
        choice: String,
        appLocked: Boolean,
    ): ApprovalActionOutcome
}
