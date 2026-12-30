package com.m57.hermescontrol.data.attention

import android.content.Context
import com.m57.hermescontrol.data.local.AuthManager
import com.m57.hermescontrol.data.local.DataScope
import com.m57.hermescontrol.data.ws.ConnectionStatus
import com.m57.hermescontrol.data.ws.HermesWsClient
import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.notification.ApprovalActionHandler
import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.ApprovalTransport
import com.m57.hermescontrol.notification.HermesApprovalTransport
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.RequestNotice
import com.m57.hermescontrol.notification.RequestNoticeCoordinator
import com.m57.hermescontrol.notification.RequestNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-wide pending requests for the active gateway connection. Owns a registry separate from the
 * notification coordinator, which is emptied whenever the app returns to the foreground.
 */
internal object PendingRequestHub : PendingRequestSource {
    internal const val SCOPE_LOCAL_KEY = "pending-requests"

    val notices = PendingRequestNotices()
    override val requests: StateFlow<List<RequestNotice>> get() = notices.snapshot

    private val started = AtomicBoolean(false)
    private var appContext: Context? = null

    fun scopeKey(scope: DataScope?): String? = scope?.persistentKey(SCOPE_LOCAL_KEY)

    fun start(
        scope: CoroutineScope,
        context: Context? = null,
        events: Flow<WsEvent> = HermesWsClient.events,
    ) {
        appContext = context?.applicationContext
        if (!started.compareAndSet(false, true)) return
        val tracker =
            PendingRequestTracker(
                notices = notices,
                currentScopeId = { scopeKey(AuthManager.currentDataScope()) },
                currentGeneration = { HermesWsClient.connectionGeneration },
            )
        scope.launch { events.collect(tracker::onEvent) }
        scope.launch { AuthManager.dataScopeFlow.collect { notices.clearOpen() } }
        scope.launch {
            HermesWsClient.connectionStatus.collect { status ->
                if (status != ConnectionStatus.CONNECTED) notices.clearOpen()
            }
        }
        scope.launch {
            RequestNoticeCoordinator.answeredServerRequests.collect { id ->
                notices.closeServerRequest(id)
            }
        }
    }

    override suspend fun decide(
        key: String,
        choice: String,
        appLocked: Boolean,
    ): ApprovalActionOutcome = decide(key, choice, appLocked, transport = null)

    internal suspend fun decide(
        key: String,
        choice: String,
        appLocked: Boolean,
        transport: ApprovalTransport?,
    ): ApprovalActionOutcome {
        val owner = AuthManager.currentDataScope() ?: return ApprovalActionOutcome.SCOPE_CHANGED
        val scopeId = scopeKey(owner) ?: return ApprovalActionOutcome.SCOPE_CHANGED
        val outcome =
            ApprovalActionHandler.handle(
                key = key,
                choice = choice,
                currentScopeId = scopeId,
                appLocked = appLocked,
                transport = transport ?: HermesApprovalTransport(owner),
                notices = notices,
            )
        if (outcome == ApprovalActionOutcome.SENT || outcome == ApprovalActionOutcome.RESOLVED) {
            closeNotificationMirror(key)
        }
        return outcome
    }

    private fun closeNotificationMirror(key: String) {
        RequestNoticeCoordinator.notices.close(key)
        RequestNoticeCoordinator.revokeActionsForKey(key)
        appContext?.let { RequestNotifications.cancel(it, key) }
    }
}
