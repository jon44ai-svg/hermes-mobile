# Deck — execution runbook (commands + attention core)

Status: **proposed, pending approval.** Execution view of
`docs/plans/deck-attention-screen.md`; companion code file: `docs/plans/deck-plugin-code.md`.

Where this runbook differs from the plan, **this runbook wins**:

- The pending-request model stays in `notification/` (`RequestNotice`, `PendingRequestNotices`,
  `ApprovalActionHandler`) and gains additive fields plus an observable snapshot. No package move.
- Delivery is **6 atomic commits** instead of 9 (steps 1–6 below).
- PR base is **`main`** (CI `android.yml` only runs on `pull_request` to `main`); the branch stacks
  on `feat/files-share-plugin` for code ancestry and is rebased after PR #1 merges.

Base: `feat/files-share-plugin` @ `a692dcea`. Branch: `feat/deck-attention-screen`.
Worktree: `/opt/data/workspace/hermes-mobile-deck`.

---

## Step 0 — Preflight commands

```bash
cd /opt/data/workspace/hermes-mobile-deck
export PATH="/opt/data/home/.local/bin:$PATH"       # mise lives here; not on PATH by default
export JAVA_HOME="$(mise where java)"              # temurin-25 (mise ls: java, gradle 9.9.3, kotlin 2.5.0)
printf 'sdk.dir=/opt/data/android-sdk\n' > local.properties   # ignored by git; fresh worktrees lack it

# Disk: /opt/data was 956 MB free (97%) at plan time. A Gradle gate needs ~1.2 GB free.
df -h /opt/data
du -sh /opt/data/.gradle/caches/9.9.3              # ~987 MB, regenerable transform cache
rm -rf /opt/data/.gradle/caches/9.9.3              # only if free space < 1.2 GB; keeps modules-2
```

Verify the checkout and toolchain:

```bash
git status --short && git log --oneline -2
./gradlew --version
```

Expected: branch `feat/deck-attention-screen`, `docs(plans): record the deck attention-screen plan`
on top, Gradle 9.9.3 + JVM 25.

Run every quality gate from this environment at the end:

```bash
./gradlew ktlintFormat ktlintCheck checkColorLiterals testDebugUnitTest lintDebug compileReleaseKotlin
```

`gh` is not installed on this host; GitHub calls use `curl` with `Authorization: Bearer $(cat
/opt/data/home/.gh_token)`.

---

## Step 1 — `feat(attention): track pending gateway requests across sessions app-wide`

### 1.1 `notification/ServerRequestNotice.kt` (edit)

Add card fields to `RequestNotice` and fill them from both classifiers:

```diff
 internal data class RequestNotice(
     val kind: RequestNoticeKind,
     /** JSON-RPC id of a modern server request; null for the legacy event path. */
     val serverRequestId: String?,
     /** Backend `request_id` used by legacy `approval.respond`. */
     val legacyRequestId: String?,
     val sessionId: String?,
     val scopeId: String,
     val preview: String?,
     val canApproveOnce: Boolean,
     val canDeny: Boolean,
     /** Folder/site requests get their own title and an Allow action. */
     val approvalKind: ApprovalKind = ApprovalKind.COMMAND,
+    /** Exact command for command approvals. Null for folder/site and non-approval kinds. */
+    val command: String? = null,
+    val description: String? = null,
+    val label: String? = null,
+    val access: String? = null,
+    val risk: String? = null,
 ) {
```

In the modern `"approval"` branch, read the extra fields locally and pass them:

```diff
         "approval" -> {
             // Malformed folder/site requests get no notification (the chat answers them with an error).
             val kindFields = parseApprovalKindFields(params) ?: return null
             val (once, deny) = approvalChoices((params["choices"] as? List<*>)?.filterIsInstance<String>())
+            val command = (params["command"] as? String)?.takeIf { it.isNotBlank() }
+            val description = (params["description"] as? String)?.takeIf { it.isNotBlank() }
             RequestNotice(
                 kind = RequestNoticeKind.APPROVAL,
                 serverRequestId = request.id,
                 legacyRequestId = params["request_id"] as? String,
                 sessionId = sessionId,
                 scopeId = scopeId,
                 preview =
                     kindFields.path
                         ?: kindFields.host
-                        ?: (params["description"] as? String)?.takeIf { it.isNotBlank() }
-                        ?: (params["command"] as? String)?.takeIf { it.isNotBlank() },
+                        ?: description
+                        ?: command,
                 canApproveOnce = once,
                 canDeny = deny,
                 approvalKind = kindFields.kind,
+                command = command,
+                description = description,
+                label = kindFields.label,
+                access = kindFields.access,
+                risk = kindFields.risk,
             )
         }
```

In the legacy `ApprovalRequest` overload:

```diff
         canApproveOnce = once,
         canDeny = deny,
         approvalKind = event.kind,
+        command = event.command?.takeIf { it.isNotBlank() },
+        description = event.description?.takeIf { it.isNotBlank() },
+        label = event.label,
+        access = event.access,
+        risk = event.risk,
     )
```

Make `PendingRequestNotices` observable and add session-close:

```diff
+import kotlinx.coroutines.flow.MutableStateFlow
+import kotlinx.coroutines.flow.StateFlow
+import kotlinx.coroutines.flow.asStateFlow
+
 internal class PendingRequestNotices(
     private val maxClosed: Int = 128,
 ) {
@@
     private val open = LinkedHashMap<String, Entry>()
     private val closed = LinkedHashSet<String>()
     private val closedServerIds = LinkedHashSet<Pair<String?, String>>()
+    private val _snapshot = MutableStateFlow<List<RequestNotice>>(emptyList())
+
+    /** Open notices in arrival order; replays never duplicate or reorder a row. */
+    val snapshot: StateFlow<List<RequestNotice>> = _snapshot.asStateFlow()
+
+    private fun publish() {
+        _snapshot.value = open.values.map { it.notice }
+    }
@@ register():
         if (key in closed || closedById) {
             return false
         }
         open[key] = Entry(notice, connectionGeneration)
+        publish()
         return true
@@ close():
         closed.add(key)
         while (closed.size > maxClosed) closed.remove(closed.first())
+        publish()
         return entry?.notice
@@ clearOpen():
+        publish() // call after open.clear()
+
+    /** Close every open notice bound to a reclaimed runtime session. */
+    @Synchronized
+    fun closeForSession(
+        runtimeSessionId: String,
+        scopeId: String? = null,
+    ): List<RequestNotice> {
+        val keys =
+            open.entries
+                .filter { (_, entry) ->
+                    entry.notice.sessionId == runtimeSessionId &&
+                        (scopeId == null || entry.notice.scopeId == scopeId)
+                }
+                .map { it.key }
+        return keys.mapNotNull { close(it) }
+    }
```

(`closeServerRequest` already calls `close`, which publishes the snapshot.)

### 1.2 `notification/ApprovalActionHandler.kt` (edit)

Publish the legacy request id when the gateway confirms the legacy answer, matching the modern
branch:

```diff
             notices.close(key)
             RequestNoticeCoordinator.revokeActionsForKey(key)
+            RequestNoticeCoordinator.publishAnswered(requestId)
             return ApprovalActionOutcome.RESOLVED
```

### 1.3 `ui/chat/ChatApprovalsDelegate.kt` (edit)

Every chat answer retires the deck row (and, for legacy ids, other surfaces' cards):

```diff
+import com.m57.hermescontrol.notification.RequestNoticeCoordinator
@@ respondToApproval():
         scope.launch(ioDispatcher) {
             if (serverRequestId != null && respondToServerRequest != null) {
                 respondToServerRequest.invoke(
                     serverRequestId,
                     buildJsonObject {
                         put("choice", choice)
                         put("all", false)
                         if (denyReason != null) put("reason", denyReason)
                     },
                 )
+                RequestNoticeCoordinator.publishAnswered(serverRequestId)
                 return@launch
             }
             rpc.send(
                 RpcMethods.APPROVAL_RESPOND,
                 ApprovalRespondParams(
                     sessionId = sessionId,
                     choice = choice,
                     all = false,
                     requestId = requestId,
                     reason = denyReason,
                 ),
             ) { id -> trackRequest(id, WsMethods.APPROVAL_RESPOND) }
+            if (requestId != null) RequestNoticeCoordinator.publishAnswered(requestId)
             // The queue can hold more pendings — surface the next one.
             replayPendingApproval(sessionId)
         }
```

### 1.4 New `data/attention/PendingRequestSource.kt`

```kotlin
package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.notification.ApprovalActionOutcome
import com.m57.hermescontrol.notification.RequestNotice
import kotlinx.coroutines.flow.StateFlow

/** Read/answer seam for the deck, so its view model is testable without WebSocket singletons. */
interface PendingRequestSource {
    val requests: StateFlow<List<RequestNotice>>

    suspend fun decide(
        key: String,
        choice: String,
        appLocked: Boolean,
    ): ApprovalActionOutcome
}
```

### 1.5 New `data/attention/PendingRequestTracker.kt`

```kotlin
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

            else -> Unit
        }
    }
}
```

### 1.6 New `data/attention/PendingRequestHub.kt`

```kotlin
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
object PendingRequestHub : PendingRequestSource {
    private const val SCOPE_LOCAL_KEY = "pending-requests"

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
```

### 1.7 `HermesControlApp.kt` (edit)

```diff
+import com.m57.hermescontrol.data.attention.PendingRequestHub
@@ onCreate():
         SessionAttentionTracker.start(appScope)
+        PendingRequestHub.start(appScope, this)
```

### 1.8 New test `app/src/test/java/com/m57/hermescontrol/data/attention/PendingRequestTrackerTest.kt`

```kotlin
package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.RequestNoticeKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRequestTrackerTest {
    private val notices = PendingRequestNotices()
    private val tracker = PendingRequestTracker(notices, { "scope-a" }, { 7 })

    private fun approval(id: String, session: String) =
        WsEvent.ServerRequest(
            id = id,
            method = "approval",
            params =
                mapOf(
                    "session_id" to session,
                    "command" to "rm -rf build",
                    "description" to "Remove build output",
                    "choices" to listOf("once", "always", "deny"),
                ),
        )

    @Test
    fun `approval registers once and a replay never duplicates`() {
        tracker.onEvent(approval("srq-1", "rt-1"))
        tracker.onEvent(approval("srq-1", "rt-1").copy(replayed = true))
        val open = notices.snapshot.value
        assertEquals(1, open.size)
        assertEquals("srq-1", open.single().serverRequestId)
        assertEquals("rm -rf build", open.single().command)
        assertEquals("Remove build output", open.single().description)
    }

    @Test
    fun `cancel closes only the matching request`() {
        tracker.onEvent(approval("srq-1", "rt-1"))
        tracker.onEvent(approval("srq-2", "rt-1"))
        tracker.onEvent(
            WsEvent.ServerRequestCancelled("srq-1", "approval", "timeout", sessionId = "rt-1"),
        )
        assertEquals(listOf("srq-2"), notices.snapshot.value.map { it.serverRequestId })
    }

    @Test
    fun `credential prompts keep a null preview and are not answerable`() {
        tracker.onEvent(
            WsEvent.ServerRequest("srq-3", "sudo", mapOf("session_id" to "rt-1", "prompt" to "secret")),
        )
        val row = notices.snapshot.value.single()
        assertEquals(RequestNoticeKind.CREDENTIAL, row.kind)
        assertEquals(null, row.preview)
        assertTrue(!row.answerable)
    }

    @Test
    fun `reclaim closes rows for that runtime session`() {
        tracker.onEvent(approval("srq-4", "rt-9"))
        tracker.onEvent(WsEvent.SessionReclaimed("rt-9", "stored-9", "idle"))
        assertTrue(notices.snapshot.value.isEmpty())
    }
}
```

### 1.9 Commands and commit

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest \
  --tests 'com.m57.hermescontrol.data.attention.*' \
  --tests 'com.m57.hermescontrol.notification.ApprovalActionHandlerTest' \
  --tests 'com.m57.hermescontrol.ui.chat.ChatApprovalsDelegateTest'
git add \
  app/src/main/java/com/m57/hermescontrol/notification/ServerRequestNotice.kt \
  app/src/main/java/com/m57/hermescontrol/notification/ApprovalActionHandler.kt \
  app/src/main/java/com/m57/hermescontrol/ui/chat/ChatApprovalsDelegate.kt \
  app/src/main/java/com/m57/hermescontrol/data/attention \
  app/src/main/java/com/m57/hermescontrol/HermesControlApp.kt \
  app/src/test/java/com/m57/hermescontrol/data/attention
git commit -m "feat(attention): track pending gateway requests across sessions"
```

---

## Step 2 — `feat(attention): reconcile pending approvals for waiting sessions`

### 2.1 Move `parseApprovalMap` out of `ui/chat/ChatApprovalsDelegate.kt`

Move the existing top-level `internal fun parseApprovalMap(map: Map<*, *>, sessionId: String?)`
from `ui/chat/ChatApprovalsDelegate.kt` unchanged to a new
`data/attention/PendingRequestParser.kt` (package `com.m57.hermescontrol.data.attention`), and add
`import com.m57.hermescontrol.data.attention.parseApprovalMap` in `ChatApprovalsDelegate.kt`.
Keep the body byte-for-byte; its tests in `ChatApprovalsDelegateTest` guard the move.

### 2.2 New `data/attention/PendingRequestReconciler.kt`

```kotlin
package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.data.local.AuthManager
import com.m57.hermescontrol.data.ws.HermesWsClient
import com.m57.hermescontrol.data.ws.WsEvent
import com.m57.hermescontrol.data.ws.contract.ApprovalPendingParams
import com.m57.hermescontrol.data.ws.contract.RpcMethods
import com.m57.hermescontrol.notification.PendingRequestNotices
import com.m57.hermescontrol.notification.requestNoticeFor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * On-demand gap filler: asks `approval.pending` for waiting sessions that have no known row (e.g.
 * a prompt raised before this process started). Read-only queue replay; failures stay silent.
 */
internal object PendingRequestReconciler {
    private const val MAX_SESSIONS = 5

    suspend fun reconcile(
        runtimeSessionIds: List<String>,
        notices: PendingRequestNotices = PendingRequestHub.notices,
        scopeId: String? = PendingRequestHub.scopeKey(AuthManager.currentDataScope()),
        generation: Int = HermesWsClient.connectionGeneration,
        call: suspend (String) -> JsonElement = { sessionId ->
            HermesWsClient.call(
                RpcMethods.APPROVAL_PENDING,
                ApprovalPendingParams(sessionId),
                suppressErrorEvent = true,
            )
        },
    ) {
        val scope = scopeId ?: return
        runtimeSessionIds.distinct().filter { it.isNotBlank() }.take(MAX_SESSIONS).forEach { sessionId ->
            val raw =
                try {
                    call(sessionId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@forEach
                }
            approvalsFrom(raw).forEach { entry ->
                if (entry["request_id"] == null && entry["prompt_id"] == null) return@forEach
                val event: WsEvent.ApprovalRequest = parseApprovalMap(entry, sessionId) ?: return@forEach
                requestNoticeFor(event, scope)?.let { notices.register(it, generation) }
            }
        }
    }

    private fun approvalsFrom(raw: JsonElement): List<JsonObject> {
        val obj = raw as? JsonObject ?: return emptyList()
        return (obj["approvals"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }
}
```

### 2.3 New test `data/attention/PendingRequestReconcilerTest.kt` (key cases)

```kotlin
package com.m57.hermescontrol.data.attention

import com.m57.hermescontrol.notification.PendingRequestNotices
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingRequestReconcilerTest {
    private fun pendingJson(vararg ids: String): JsonElement =
        buildJsonObject {
            put(
                "approvals",
                buildJsonArray {
                    ids.forEach { id ->
                        add(
                            buildJsonObject {
                                put("request_id", id)
                                put("command", "rm -rf build")
                                put("session_id", "rt-1")
                                put("choices", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("once")); add(kotlinx.serialization.json.JsonPrimitive("deny")) })
                            },
                        )
                    }
                },
            )
        }

    @Test
    fun `parses every pending approval and dedupes on a second pass`() = runTest {
        val notices = PendingRequestNotices()
        val calls = mutableListOf<String>()
        val call: suspend (String) -> JsonElement = { id -> calls += id; pendingJson("req-1", "req-2") }

        PendingRequestReconciler.reconcile(listOf("rt-1"), notices, "scope-a", 3, call)
        PendingRequestReconciler.reconcile(listOf("rt-1"), notices, "scope-a", 3, call)

        assertEquals(listOf("req-1", "req-2"), notices.snapshot.value.mapNotNull { it.legacyRequestId })
        assertEquals(listOf("rt-1", "rt-1"), calls)
    }

    @Test
    fun `failed reads stay silent and cap at five sessions`() = runTest {
        val notices = PendingRequestNotices()
        var calls = 0
        val call: suspend (String) -> JsonElement = { calls++; error("offline") }

        PendingRequestReconciler.reconcile((1..9).map { "rt-$it" }, notices, "scope-a", 3, call)

        assertEquals(5, calls)
        assertTrue(notices.snapshot.value.isEmpty())
    }
}
```

### 2.4 Commands and commit

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest \
  --tests 'com.m57.hermescontrol.data.attention.*' \
  --tests 'com.m57.hermescontrol.ui.chat.ChatApprovalsDelegateTest'
git add \
  app/src/main/java/com/m57/hermescontrol/data/attention/PendingRequestParser.kt \
  app/src/main/java/com/m57/hermescontrol/data/attention/PendingRequestReconciler.kt \
  app/src/main/java/com/m57/hermescontrol/ui/chat/ChatApprovalsDelegate.kt \
  app/src/test/java/com/m57/hermescontrol/data/attention/PendingRequestReconcilerTest.kt
git commit -m "feat(attention): reconcile pending approvals for waiting sessions"
```

---

## Step 3 — `feat(attention): carry session titles and runtime ids in the live snapshot`

### 3.1 `data/model/SessionLiveStatus.kt` (edit)

```diff
+/** One live session row from `session.active_list`, keyed by its stored session id. */
+data class ActiveSessionSummary(
+    val runtimeId: String,
+    val title: String? = null,
+    val source: String? = null,
+    val lastActive: Double? = null,
+)
+
 /**
  * Parsed authoritative snapshot of live sessions.
  */
 data class LiveSessionSnapshot(
     val statusByStoredId: Map<String, SessionLiveStatus> = emptyMap(),
     val storedIdByRuntimeId: Map<String, String> = emptyMap(),
+    val sessionsByStoredId: Map<String, ActiveSessionSummary> = emptyMap(),
 )
```

### 3.2 `data/ws/SessionLiveStatusSource.kt` (edit)

```diff
         val statusByStoredId = mutableMapOf<String, SessionLiveStatus>()
         val storedIdByRuntimeId = mutableMapOf<String, String>()
+        val sessionsByStoredId = mutableMapOf<String, ActiveSessionSummary>()
 
         for (item in response.sessions) {
             val runtimeId = item.id?.trim()
             val storedId = item.sessionKey?.trim()
             if (runtimeId.isNullOrEmpty() || storedId.isNullOrEmpty()) {
                 continue
             }
             storedIdByRuntimeId[runtimeId] = storedId
+            sessionsByStoredId[storedId] =
+                ActiveSessionSummary(
+                    runtimeId = runtimeId,
+                    title = item.title?.trim()?.takeIf { it.isNotEmpty() },
+                    source = item.source?.trim()?.takeIf { it.isNotEmpty() },
+                    lastActive = item.lastActive,
+                )
             when (item.status?.trim()?.lowercase()) {
@@
         return LiveSessionSnapshot(
             statusByStoredId = statusByStoredId,
             storedIdByRuntimeId = storedIdByRuntimeId,
+            sessionsByStoredId = sessionsByStoredId,
         )
```

Add test assertions to the existing decoder test class: a `session_key`/`id`/`title` pair lands in
`sessionsByStoredId[storedId]` with the runtime id and title, and legacy status decoding is
unchanged. Update any equality assertions on `LiveSessionSnapshot` in existing tests to include the
new map.

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest --tests '*SessionLiveStatus*' --tests '*LiveStatus*'
git add \
  app/src/main/java/com/m57/hermescontrol/data/model/SessionLiveStatus.kt \
  app/src/main/java/com/m57/hermescontrol/data/ws/SessionLiveStatusSource.kt \
  app/src/test
git commit -m "feat(attention): carry session titles in the live snapshot"
```

---

## Step 4 — `feat(plugin-deck): add the deck plugin with the approval queue`

The full code for this step is in the companion file `docs/plans/deck-plugin-code.md`:

| File | Action |
| --- | --- |
| `plugin/deck/DeckPlugin.kt` | new |
| `plugin/deck/DeckViewModel.kt` | new |
| `plugin/deck/DeckScreen.kt` | new |
| `plugin/deck/DeckCards.kt` | new |
| `plugin/BuiltInPlugins.kt` | add `add(DeckPlugin)` unconditionally |
| `values/strings.xml` | add `plugin_deck_*` strings (block in companion) |
| `docs/plugins.md` | add "Built-in: Deck" section |
| `test/.../plugin/deck/DeckPluginTest.kt`, `DeckViewModelTest.kt` | new |

Commands after writing those files:

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest \
  --tests 'com.m57.hermescontrol.plugin.deck.*' \
  --tests 'com.m57.hermescontrol.plugin.PluginRegistryTest'
git add \
  app/src/main/java/com/m57/hermescontrol/plugin/deck \
  app/src/main/java/com/m57/hermescontrol/plugin/BuiltInPlugins.kt \
  app/src/main/res/values/strings.xml \
  docs/plugins.md \
  app/src/test/java/com/m57/hermescontrol/plugin/deck
git commit -m "feat(plugin-deck): add the deck plugin with the approval queue"
```

---

## Step 5 — `feat(plugin-deck): show live sessions, agents and finished work`

Adds the live snapshot/roster/attention wiring sketched in `DeckViewModel` (companion file) and the
Working / Finished sections in `DeckScreen.kt` + `DeckCards.kt`. Behaviour to keep:

- Apply snapshots with `SessionLiveStatusReducer.applySnapshot`; apply events with
  `SessionLiveStatusReducer.applyWsEvent` (never hand-roll transitions; preserves #1642 waiting
  reasons).
- Mark `finishedBetween(before, after)` sessions through `SessionAttentionStore.markFinished(...,
  failed = false, overwrite = false)` (same rule as `SessionsViewModel`).
- 30 s poll only while the screen is resumed (`LIFE_STATUS_POLL_INTERVAL_MS` equivalent
  `30_000L`); refresh on `ChangeEventHub.events.filter { it.type == ChangeEvents.SESSIONS }`.
- Titles for finished marks not in the active snapshot: one REST call
  `ApiClient.hermesApi.getSessions(limit = 100, order = "recent")`, bounded to once per refresh.
- Subagent expand: `SubagentRepository.listSubagents(runtimeId)` at most once per expanded session,
  mark unsupported (null response) as unavailable, never show an error state for it.

Commands:

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest --tests 'com.m57.hermescontrol.plugin.deck.*'
git add app/src/main/java/com/m57/hermescontrol/plugin/deck app/src/test/java/com/m57/hermescontrol/plugin/deck
git commit -m "feat(plugin-deck): show live sessions, agents and finished work"
```

---

## Step 6 — `feat(plugin-deck): stop a working turn from the deck`

Overflow on a `WORKING` row with a known runtime id → confirm dialog → typed RPC:

```kotlin
private fun interruptSession(runtimeId: String): Boolean =
    runCatching {
        HermesWsClient.send(RpcMethods.SESSION_INTERRUPT, SessionInterruptParams(runtimeId))
        true
    }.getOrDefault(false)
```

Test: confirm is required; runtime id (not stored id) is sent; no runtime id ⇒ no action; failure
shows the stop-failed notice and keeps the row.

```bash
./gradlew ktlintFormat
./gradlew testDebugUnitTest --tests 'com.m57.hermescontrol.plugin.deck.DeckViewModelTest'
git add app/src/main/java/com/m57/hermescontrol/plugin/deck app/src/test/java/com/m57/hermescontrol/plugin/deck
git commit -m "feat(plugin-deck): stop a working turn from the deck"
```

---

## Step 7 — Final gates, push, PR (no `gh` CLI here)

```bash
./gradlew ktlintFormat && ./gradlew ktlintCheck
./gradlew checkColorLiterals
./gradlew test                       # CI runs ./gradlew test, not only testDebugUnitTest
./gradlew lintDebug compileReleaseKotlin
git status --short                   # must be clean
git push -u origin HEAD
```

Open the PR with the GitHub API (CI `android.yml` runs on `pull_request` → `main`):

```bash
python3 - <<'PY'
import json, urllib.request
token = open('/opt/data/home/.gh_token').read().strip()
body = """## Summary

Adds Deck, a drawer screen that lists pending approvals across sessions, live sessions/agents and finished-but-unread results, and answers approvals inline (once/deny) under the same safety rules as the notification action.

## Description

...
"""
req = urllib.request.Request(
    'https://api.github.com/repos/jon44ai-svg/hermes-mobile/pulls',
    data=json.dumps({
        'title': 'feat(plugin-deck): add a deck for agents, chats and approvals',
        'head': 'feat/deck-attention-screen',
        'base': 'main',
        'body': body,
    }).encode(),
    headers={'Authorization': f'Bearer {token}', 'Accept': 'application/vnd.github+json',
             'Content-Type': 'application/json'},
    method='POST',
)
print(urllib.request.urlopen(req).read().decode())
PY
```

PR template constraints from `check_pr_template.py`: Conventional-Commit title; `## Summary` ≥ 10
chars; `## Description` and `## How to test` ≥ 20; Type-of-Change `Feature` ticked; **every**
checklist box ticked (state exceptions inline as `- [x] … — N/A: <reason>`); screenshots section only
needed for `ui/`/`theme/`/`res/drawable*` changes (this PR touches none of them). Record the real
command outputs in How to test and state that on-device verification is pending (no device attached
to this host).

---

## Command index (copy-paste order)

```bash
# 0 preflight
cd /opt/data/workspace/hermes-mobile-deck
export PATH="/opt/data/home/.local/bin:$PATH"
export JAVA_HOME="$(mise where java)"
printf 'sdk.dir=/opt/data/android-sdk\n' > local.properties
df -h /opt/data
[ "$(df --output=avail -k /opt/data | tail -1)" -lt 1200000 ] && rm -rf /opt/data/.gradle/caches/9.9.3
./gradlew --version

# after step 1 files: ktlintFormat; testDebugUnitTest --tests 'com.m57.hermescontrol.data.attention.*' --tests '...ApprovalActionHandlerTest' --tests '...ChatApprovalsDelegateTest'; commit
# after step 2 files: same filters + ChatApprovalsDelegateTest; commit
# after step 3 files: --tests '*SessionLiveStatus*' --tests '*LiveStatus*'; commit
# after step 4 files: --tests 'com.m57.hermescontrol.plugin.deck.*' --tests '...PluginRegistryTest'; commit
# after step 5 files: --tests 'com.m57.hermescontrol.plugin.deck.*'; commit
# after step 6 files: same; commit

# 7 gates + push + PR
./gradlew ktlintFormat ktlintCheck checkColorLiterals test lintDebug compileReleaseKotlin
git push -u origin HEAD
```
