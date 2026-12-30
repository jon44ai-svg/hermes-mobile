# Plan — Deck: one triage screen for agents, chats and approvals

Status: **implemented — pending PR review and on-device verification.** Shipped in six atomic commits
on `feat/deck-attention-screen` per the execution runbook below.

> **Execution view:** commands and target code files live in
> [`deck-execution-runbook.md`](deck-execution-runbook.md) and
> [`deck-plugin-code.md`](deck-plugin-code.md). Where they differ from this document (pending-request
> model stays in `notification/`, 6 commits, PR base `main`), the runbook wins.

- Target repo: `hermes-mobile` (`com.m57.hermescontrol`)
- Base: `feat/files-share-plugin` @ `a692dcea` (PR #1, the only branch that ships the in-app
  plugin API today; `origin/main` has no `plugin/` package — verified with `git ls-tree`)
- Work branch: `feat/deck-attention-screen`
- Worktree: `/opt/data/workspace/hermes-mobile-deck` (23 MB tracked checkout; the shared checkout
  `/opt/data/workspace/hermes-mobile` was switched to `feat/ci-apk-auto-updates` with unrelated
  uncommitted edits at 14:27 UTC while this plan was being researched, so work is isolated in a
  separate worktree and that tree is left untouched)

Line references below are against `feat/files-share-plugin` @ `a692dcea` unless marked otherwise.

---

## 1. TL;DR

Hermes Mobile today shows one conversation at a time. Approvals, questions and secrets only appear
inside the chat that is currently open (`ChatViewModel` + `ChatApprovalsDelegate`), live status only
exists inside History (`SessionsViewModel`), and the only cross-session approval surface is a
notification shade action that is limited to **Allow once / Deny** and is retired the moment the app
returns to the foreground (`ChatNotificationService.kt:234-237`). If three agents are working and two
of them stop for permission, the user has to remember which chats are running, open each one, and
find the prompt — the exact "prompt lives inside the thread" pattern Claude's own docs warn about
(§3).

**Deck** is one drawer screen that puts every open decision, every live session/agent, and every
finished-but-unseen result on a single ordered page:

1. **Needs a decision** — all pending approvals across sessions, answerable inline in one tap
   (Allow once / Deny), plus clarify and credential prompts that deep-link into their chat.
2. **Working now** — every live session with its status, live subagent/background counts, and an
   expandable subagent list. Tap opens the chat; Back returns to Deck.
3. **Finished while you were away** — the existing `DONE` / `FAILED` marks
   (`SessionAttentionStore`), one tap to read.

It is delivered as a built-in in-app plugin (`DeckPlugin`, id `deck`) plus a small core layer that
captures pending gateway requests app-wide. The answering rules are not reinvented: they reuse the
already-tested notification safety path (`ApprovalActionHandler`: exact request identity, socket
generation, scope match, app-lock refusal, `once`/`deny` only, `all=false`) so a deck approval can
never do more than a shade approval can.

---

## 2. What exists today (evidence)

| Capability | Where it lives now | Limit for multi-agent work |
| --- | --- | --- |
| Approval cards | Per-chat list in `ChatViewModel` via `ChatApprovalsDelegate` (`ui/chat/ChatApprovalsDelegate.kt`: `handleApprovalRequest` ~33, `respondToApproval`:185) | Only visible for the session whose `ChatScreen` is mounted. One `ChatViewModel` per screen. |
| Pending-approval capture across sessions | `RequestNoticeCoordinator.notices` / `PendingRequestNotices` (`notification/ApprovalActionHandler.kt:120`, `notification/ServerRequestNotice.kt:148`), fed only by `ChatNotificationService.alertRequest` (`ChatNotificationService.kt:540`) | Populated only while the foreground service is posted and `AuthManager.notificationEnrollment(owner) != null`; `clearOpen()` on foreground (`ChatNotificationService.kt:234`). Not a UI source of truth. |
| Remote approval action | Notification action → `ApprovalActionHandler.handle` (`ApprovalActionHandler.kt:163`): once/deny only, refuses `always`/`session`, checks app lock (`:173`), scope (`:179`), socket generation, sends exact `serverRequestId` with `all=false` (`:194`) | Shade-only; retired in foreground; legacy (non-server-request) answers do not publish an "answered" event back to open chats (only the modern branch calls `publishAnswered`). |
| Pending-request classification | `requestNoticeFor(ServerRequest)` (`ServerRequestNotice.kt:57`), `requestNoticeFor(ApprovalRequest)` (`:119`), `parseApprovalKindFields` (`data/ws/ApprovalKind.kt:37`) classify approval / clarify / credential and validate folder/site payloads | Already the right policy, but owned by the notification package. |
| Live session status | `SessionLiveStatusReducer` (`ui/sessions/SessionLiveStatusReducer.kt:18`) over `WsEvent`s + `session.active_list` snapshots (`data/ws/SessionLiveStatusSource.kt:35`), tracked only while History is on screen with a 30 s visible-only poll (`SessionsViewModel.kt:465,1887`) | No live view from anywhere else; snapshot decoder discards titles and runtime ids beyond a `runtime→stored` map (`data/model/SessionLiveStatus.kt:62`). |
| Live work counts | `subagent.roster` via `HermesSessionLiveStatusSource.fetchLiveWorkRoster()` (`SessionLiveStatusSource.kt:180`), `LiveWorkCounts(subagents, background)` (`data/model/SubagentModels.kt`) | Only shown as badges in History. |
| Live subagents | `SubagentRepository.listSubagents(runtimeSessionId)` (`data/ws/SubagentRepository.kt:35`), `subagent.tail` in chat | Only reachable inside the owning chat. |
| "Finished, not opened" | `SessionAttentionStore` (`data/session/SessionAttentionStore.kt:19`), recorder app-wide via `SessionAttentionTracker.start(appScope)` (`HermesControlApp.kt:67` on this branch) | Only shown in History rows; marks clear when the chat opens (`setViewing`, `:84`). |
| Deep link into a chat + return | `NavigationController.openChatSession(sessionId)` (`NavigationController.kt:130`), `queueChatNavigation` (`:224`), back handler returns via `chatReturnScreen` (`Navigation.kt:383-397`) | "Return to origin" exists; scroll/expanded state of the origin screen is not preserved because `queueChatNavigation` resets the stack to `[ChatScreen]`. |
| Plugin surface | `HermesPlugin`/`PluginRegistry`/`PluginScreenHost`; plugin screens are drawer destinations under **App plugins** (`Navigation.kt:603-611`), primary-screen navigation (`NavigationController.isPrimaryScreen` includes registered plugin screens), and denied while profile lock is on (`docs/plugins.md`) | Plugin API exists only on PR #1 (`feat/files-share-plugin`), not `main`. |
| Reference plugin | `plugin/files/FileSharePlugin.kt` + `FileShareScreen.kt`; uses `viewModel(key = "plugin-files-share")` (`FileShareScreen.kt:116`) | Screen-only pattern; state lives in an existing built-in view model. |

**Consequence.** A correct Deck cannot be built only from the current notice registry: it is empty
in the foreground, which is where the Deck is used. We need an app-wide pending-request registry fed
from the same `HermesWsClient.events` broadcast that `SessionAttentionTracker` already collects, and
the screen needs richer live-session data than the snapshot decoder currently returns.

---

## 3. Prior art

| Product | Pattern | What Deck borrows / avoids |
| --- | --- | --- |
| **Claude Code — Projects / Overview** [P1] | One Overview pane lists threads by state: finished, ready for review, **waiting on you**. But "Unblock a thread waiting on approval: When a thread needs your approval, the prompt is inside that thread and the thread waits until you answer it there." [P1] | Borrow the state-grouped overview and the "Waiting on you" naming. **Avoid** sending the user into the thread to answer: approvals are answerable on Deck itself; only free-text/secret prompts deep-link. |
| **Codex — agents dashboard** [P2][P3] | Summary counts "Need input / Working / Ready for review"; the guidance is "check Need input first" [P2]. Scripted agents stop until a human answers; if a task stops you "open it and check for a pending approval" [P3] | Borrow the priority order (decisions first) and always-visible counts. Avoid "open each task to find out why it stopped": the reason is on the card. |
| **Linear — Triage** [P4] | A special team Inbox that collects incoming work before it enters the workflow; review and act with single keys (accept / decline / duplicate / snooze). | Borrow the "one intake queue, single decisive actions, old items first" model; no snooze in v1 (adds state and a second place to look). |
| **Slack — Activity triage hub** [P5] | One feed consolidating mentions, threads and app notifications; bulk clear and "mark done"; reduce noise, no tab-switching. | Borrow the single feed and bulk actions with explicit confirmation. Avoid infinite-scroll feed shape: Deck is a short priority queue with section headers. |
| **Hermes Mobile notification approval** (in-repo) [V1] | From the shade, only `once` / `deny` are possible; `always`/`session` are refused; answers are pinned to scope, socket generation and exact request id. | Reuse this exact safety bar and its tests; Deck adds no new authority. |

[P1] https://code.claude.com/docs/en/claude-projects
[P2] https://proflead.dev/posts/openai-codex-agents-dashboard-codex-queue/index.md (search-result excerpt)
[P3] https://help.openai.com/en/articles/11369540-using-codex-cloud (search-result excerpt)
[P4] https://linear.app/docs/triage
[P5] https://slack.com/blog/news/slack-activity-triage-for-notifications (search-result excerpt)

---

## 4. Goals and non-goals

### Goals

- One screen answers three questions without opening a chat: **What needs a decision? What is
  running? What finished while I was away?**
- Answer any pending gateway approval from outside its chat with **Allow once** or **Deny**, using
  the same request identity/scope/generation guarantees as the notification action.
- Never lose track of a pending prompt when the app is in the foreground on another screen.
- Open any session/agent's chat in one tap, with **Back returning to Deck** and Deck's position
  remembered.
- Keep the per-card interaction cost to one decision and at most one navigation.

### Non-goals (deliberately cut)

- **No `always` / `session` approvals from Deck.** The notification path refuses them
  (`ApprovalActionHandler.kt:174`); a remote surface that can rewrite the gateway's permission
  policy is a separate, explicit design.
- **No answering clarify, sudo, secret or vault prompts inline.** Mirrors the notification policy
  (`ServerRequestNotice.kt` classifies them as non-answerable); Deck shows them as "Open chat to
  answer" so credentials never leave the chat composer.
- **No multi-profile / multi-connection support.** Deck covers the active connection's active server
  profile. Profiles and Bots have their own screens.
- **No snooze, mute, per-session filters or "approve automatically" rules.** They add hidden state
  and a second reason something is not visible.
- **No new navigation key or drawer section.** A plugin screen is a primary screen already.
- **No changes under `ui/` or `theme/`, no drawables, no new dependencies or permissions.** Keeps the
  PR inside the plugin/data boundary (and avoids the PR-template screenshot gate; see §8).
- **No server/gateway changes.** Everything is client-side over existing RPCs.

---

## 5. UX specification

### 5.1 Entry point

- Drawer, **App plugins** section → **Deck** (`PluginScreen.label = "Deck"`, icon
  `Icons.Filled.Notifications`, screen title **Command deck**).
- Because plugin screens are primary screens, opening Deck clears the stack to `[Chat, Deck]`.
- Deck is denied while the profile lock is on, like every plugin screen (`docs/plugins.md`).

### 5.2 Screen structure (single scroll, priority order)

Top bar: title `Command deck`, refresh action, no FAB. One `LazyColumn` with these sections in fixed
order; empty sections are omitted rather than shown empty:

| Order | Section | Contents | Why this order |
| --- | --- | --- | --- |
| 0 | Status strip | `3 waiting · 2 working · 1 finished` (only non-zero parts shown) + "Reconnecting / Offline" chip when the socket is not connected | Immediate orientation, no reading of rows required. |
| 1 | **Needs a decision** | Pending approvals (command, folder, site), then clarify questions, then credential prompts | Blocked agents cannot progress; oldest first so a prompt never times out while the user reads newer ones. This mirrors FIFO legacy `approval.respond` order. |
| 2 | **Working now** | Sessions with `WORKING` or `WAITING*` status, live subagent/background counts, expandable subagents | After decisions: see what is still moving and jump in if needed. Sessions waiting are also linked to section 1 when the exact prompt is known. |
| 3 | **Finished while you were away** | `DONE` / `FAILED` marks from `SessionAttentionStore` not currently live, capped at 10, alpha-sorted by title | Lowest urgency; reading one clears its mark through the existing `setViewing` path. |

Ordering inside sections: approvals by arrival sequence (oldest first); working by status urgency
(`WAITING_APPROVAL` → `WAITING_CLARIFY` → `WAITING` → `WORKING`), then title; finished alpha-sorted
(store marks carry no timestamp — verified `SessionAttentionStore` stores a map/set, no time — so no
recency claim is made).

**Empty state** (no items in any section): `Nothing needs you` + subtitle + secondary action
"Open History". **Error state**: only for a failed live snapshot load with nothing cached:
`Couldn't load sessions` + Retry; pending approvals from the event stream still show above it.
**Loading**: skeleton rows only on cold start before first snapshot; no spinner over live data.
**Pull-to-refresh**: re-fetches `session.active_list`, `subagent.roster`, titles and reconciles
`approval.pending` for waiting sessions. The 30 s poll is a backstop while visible only.

### 5.3 Card anatomy

Every card has: a **primary line** (who + what), at most **two lines of context**, and actions. All
action targets are ≥ 48 dp; all icon-only controls get content descriptions (DESIGN.md
accessibility). Status uses an icon/label pair or text chip, never colour alone.

| Type | Primary line | Context | Actions |
| --- | --- | --- | --- |
| Command approval | `<session title>` + chip `Command` + "wants to run" | monospace command (≤ 3 lines, ellipsis), optional description, optional risk note | **Deny** (tonal), **Allow once** (filled), **Open** (text) |
| Folder approval (`kind=access`) | `<session title>` + chip `Folder` + "wants access to" | path (monospace), `read` / `read_write`, risk note if present | same as command |
| Site approval (`kind=network`) | `<session title>` + chip `Site` + "wants network access to" | label + host, risk note | same as command |
| Clarify | `<session title>` + chip `Question` | question text (first question / text; ellipsized) | **Open** only; muted helper "Answer in chat" |
| Credential (sudo/secret/vault) | `<session title>` + chip `Secret` / `Password` | never the prompt text — "Needs input in chat to continue" | **Open** only |
| Working session | `<session title>` + status chip (`Working`, `Needs approval`, `Needs answer`, `Needs input`) | optional source/model line; "2 subagents · 1 background" when roster counts exist; elapsed omitted (not tracked) | row tap = **Open**; overflow: **Stop turn** when `WORKING` (confirm dialog "Stop the running turn in <title>?") |
| Subagent (inside expanded session) | goal (ellipsized) or "Subagent <id>" + status | `model`, `elapsed_seconds` / `last_tool` / `tool_count` when present; depth indent for children | row tap = **Open parent chat** |
| Finished | `<session title>` + `Finished` (success status colour) or `Failed` (error status colour) | "Tap to read" | row tap = **Open** |

Muted, non-interactive states: "Open unavailable" on a pending item whose session cannot be mapped
to a stored id yet (the approval buttons still work; answering does not need the stored id).

### 5.4 Decision semantics (one tap, reversible only by honesty)

- **Allow once** sends `{choice:"once", all:false}` to the exact `serverRequestId` (or
  `approval.respond` with the exact `request_id` + `session_id` for legacy events), then removes
  the card only after the send is queued (modern) or resolved (legacy), matching
  `ApprovalActionOutcome.SENT` vs `RESOLVED` (`ApprovalActionHandler.kt`). Copy is explicit:
  snackbar **"Allowed once"** / **"Denied"**; a queued response is not claimed as gateway acceptance.
- **Deny** sends `{choice:"deny", all:false}` with the same identity. Folder/site deny supports an
  optional reason in the chat card (`SandboxApprovalCard`), not in Deck v1 — one tap, no nested
  dialog.
- While a response is in flight, that card's buttons are disabled and a second tap on the same
  key is ignored (`responding` set in the handler).
- Outcomes map to UI:
  - `SENT` / `RESOLVED` → remove card, snackbar.
  - `STALE` / `SCOPE_CHANGED` → remove card (the request no longer exists in this scope), snackbar
    "That request is already resolved".
  - `DISCONNECTED` / `FAILED` → keep card, snackbar "Not sent — check the connection"; refresh
    reconciles.
  - `REFUSED` → keep card, no send; if app lock or scope changed the whole screen is exiting anyway.
- **Bulk (section header when ≥ 2 approvals):** text action **"Allow all once (N)"** and **"Deny
  all"** open a confirm dialog listing the affected requests (session + summary, scrollable). Confirm
  answers sequentially through the same per-item handler, re-checking each item's identity,
  generation and scope at send time; stops on scope/disconnect and reports "2 allowed, 1 still
  waiting: connection lost". Never offers bulk `always`/`session`.

### 5.5 Low-cognitive-load rules (design constraints, testable by inspection)

1. One ordered page, no tabs, no filters; section headers only.
2. A card's visible actions are never more than three (Deny, Allow once, Open), and normally one
   (Open).
3. Oldest decision first; new items appear without reordering the card being read (append order).
4. Summary counts always visible while scrolling (sticky status strip).
5. Nothing critical is hidden behind swipe, long-press or an overflow: Deny/Allow/Open are buttons.
   Only destructive **Stop turn** is in an overflow + confirm.
6. Plain-language copy; command/path/host shown verbatim in monospace; no jargon like "server
   request".
7. No hardcoded colours; chips use `LocalHermesStatusColors` + theme surfaces; font scale and RTL
   follow existing `HermesScaffold`/Material behaviour; previews include large-text and Arabic.

### 5.6 Avoiding context switching

- Tapping any card row calls `NavigationController.openChatSession(storedSessionId)`
  (`NavigationController.kt:130`) — the existing list-origin path. It resets the stack to
  `[Chat]`, arms `chatReturnScreen = Deck`, and the chat's Back handler re-navigates to Deck
  (`Navigation.kt:383-397`).
- Because the Deck entry is recreated on return, its ephemeral scroll and expanded-subagent state
  would be lost. A small process-lifetime `DeckUiMemory` (scroll anchor key + expanded session ids)
  restores the position; it is cleared on scope change. No persistence into Room/SharedPreferences.
- Opening a chat does not clear other pending items; the Deck reflects answers made inside the chat
  as soon as the chat's response is observed (§6.4).
- Pending items answerable on Deck do **not** require opening the chat — the core of the feature.

---

## 6. Architecture

```
HermesWsClient.events (broadcast, singleton)
        │
        ▼
PendingRequestTracker (app scope, like SessionAttentionTracker)
        │  classify (shared with notifications), dedupe, upgrade legacy↔server
        ▼
PendingRequestHub.registry : PendingRequestRegistry  ── StateFlow<List<PendingRequest>>
        │                                    ▲
        │ decide() → ApprovalActionHandler   │ close on cancel/expire/answered
        ▼
ApprovalTransport (HermesWsClient.respondToServerRequestOnSocket / approval.respond)

DeckViewModel (plugin/deck, key="plugin-deck")
   ├─ PendingRequestHub + reconciler (approval.pending)
   ├─ SessionLiveStatusSource + SessionLiveStatusReducer (active_list + events)
   ├─ SessionAttentionStore (DONE / FAILED marks)
   ├─ subagent.roster counts, subagent.list on expand, session.interrupt
   └─ ApiClient.hermesApi.getSessions (title fallback)
        │
        ▼
DeckScreen (HermesScaffold, LazyColumn: strips, sections, cards, dialogs)
```

### 6.1 Promote the pending-request safety model to a shared layer

New package `data/attention/`; the notification files keep their behaviour and public shapes:

- **`PendingRequest.kt`** — moves `RequestNoticeKind`, `RequestNotice` and both `requestNoticeFor`
  overloads out of `notification/ServerRequestNotice.kt` (it already depends on
  `data/ws.ApprovalKind` / `parseApprovalKindFields`, lines 37). The model gains the fields a card
  needs that notifications never read: `command`, `description`, `label`, `access`, `risk`, and a
  `sequence: Long` for stable arrival order. `preview` stays for the shade. `RequestNotice` /
  `RequestNoticeKind` remain as `typealias`es in the notification package so existing tests and
  `RequestNotifications` compile unchanged.
- **`PendingRequestRegistry.kt`** — promotes `PendingRequestNotices` (`ServerRequestNotice.kt:148`)
  into a shared registry with a public read model: `StateFlow<List<PendingRequest>>` snapshot in
  arrival order (`register` currently updates a private map; the new state flow is additive).
  Existing dedupe/closed-id logic is unchanged (replays and cancelled ids stay suppressed). Add
  **identity upgrade**: a modern `ServerRequest` carries `request_id`/`prompt_id` matching a legacy
  `ApprovalRequest`; when both are seen, merge to one row keyed by the server id instead of showing
  two cards. The same merge rule already exists in `ChatApprovalsDelegate.handleApprovalRequest`
  (~33-70), so the behaviour is aligned, not new invention.
- **`ApprovalTransport.kt`** — moves `ApprovalActionOutcome`, `ApprovalTransport`,
  `HermesApprovalTransport`, `parseApprovalRespondResolvedCount` and `ApprovalActionHandler` out of
  `notification/ApprovalActionHandler.kt`; `RequestNoticeCoordinator` stays in notification. The
  handler keeps its exact checks (app lock `:173`, choice legality `:174`, `canApproveOnce`/`canDeny`
  `:177-178`, scope `:179`, generation, `all=false` `:194`, single-flight `responding`). It takes the
  registry as a parameter already (`:170`), so Deck uses a second registry instance with the same
  handler.
- **`PendingRequestParser.kt`** — moves `parseApprovalMap` out of `ui/chat/ChatApprovalsDelegate.kt`
  so both chat and the reconciler parse `approval.pending` entries identically.

This refactor is one commit, mechanical except the two add-ons (observable snapshot, legacy↔server
merge), and `ApprovalActionHandlerTest` / `ChatApprovalsDelegateTest` must pass with only import
updates.

### 6.2 App-wide capture (`data/attention/PendingRequestTracker.kt` + `PendingRequestHub.kt`)

- Started in `HermesControlApp.onCreate` next to `SessionAttentionTracker.start(appScope)`
  (`HermesControlApp.kt:67`), collecting `HermesWsClient.events`.
- Scope + connection pinning mirrors notifications: each row records the current scope key
  (`DataScope.persistentKey` style via `AuthManager.currentDataScope()`) and the
  `HermesWsClient.connectionGeneration`. On scope change or logout: drop all rows and reset closed
  memory. On disconnect: drop rows (they cannot be answered on a dead socket), keep closed identity
  memory for the scope, and let reconnect replay plus reconciliation refill.
- Events handled:
  - `WsEvent.ServerRequest` → classify with the shared classifier. Approval rows keep id, choices,
    kind fields; clarify and credential rows are recorded as **Open chat** items with no preview for
    credentials (same policy as `ServerRequestNotice.kt`). Malformed folder/site approval payloads
    are skipped, not queued (`parseApprovalKindFields` returns null → refused).
  - `WsEvent.ApprovalRequest` → legacy approval rows (exact `requestId`, `sessionId`, choices).
  - `WsEvent.ServerRequestCancelled`, `ClarifyExpire`, `SudoExpire`/`SecretExpire`/`Vault*Expire` →
    close the matching row by server id or legacy request id and session.
  - `WsEvent.SessionReclaimed` / disconnect → rows for that runtime session are dropped; the stored
    session survives and shows under finished/live according to its marks.
- Hub reads are exposed as a `PendingRequestSource` interface (`requests: StateFlow<...>`,
  `decide(key, choice)`, `refresh...`) so `DeckViewModel` tests use a fake without touching
  `HermesWsClient` or `AuthManager` singletons.
- `approval.pending` reconciliation (`PendingRequestReconciler`): when Deck opens/refreshes, or a
  live session is `WAITING_APPROVAL` with no known row, call
  `RpcMethods.APPROVAL_PENDING` with the runtime session id for at most 5 waiting sessions, parse
  every `approvals` entry (not just the first, unlike `ChatApprovalsDelegate.handleApprovalPendingResult`)
  and merge into the registry. Read-only queue replay; errors ignored; no polling loop of its own.

### 6.3 Answer coordination across surfaces

- **Deck answers**: `ApprovalActionHandler.handle(key, choice, currentScopeId, ProfileLock.isLocked,
  HermesApprovalTransport(owner), hub.registry)`. On `SENT`/`RESOLVED` also:
  - close the matching entry in `RequestNoticeCoordinator.notices` if present and cancel its shade
    notification via `RequestNotifications.cancel(context, key)` (same key formula, so ids match);
  - revoke its action tokens.
- **Chat answers** (`ChatApprovalsDelegate.respondToApproval`, `:185`) and **shade answers** must
  remove the Deck row. Unify on one signal: `RequestNoticeCoordinator.publishAnswered(id)` already
  fires for modern shade answers and is collected by `ChatViewModel` (`ChatViewModel.kt:1240-1244`)
  to cancel the chat card. Extend it to publish **legacy request ids as well** (the handler currently
  returns before publishing on the legacy path) and to be called from
  `ChatApprovalsDelegate.respondToApproval` after a send; the hub collector closes rows by either id.
  `ChatViewModel.cancelServerRequest` matches both `serverRequestId` and `requestId` already, so
  publishing legacy ids also fixes chat cards not retiring when the shade answered a legacy prompt.
- **No double answer**: only one surface can win because each surface's handler checks the row is
  still open and single-flights per key; the loser sees `STALE` and removes its card.
- Notifications remain unchanged in behavior and policy; the shared refactor is compile-compatible.

### 6.4 Live sessions, agents and finished work (`plugin/deck/DeckViewModel.kt`)

- **Snapshot enrichment**: extend `LiveSessionSnapshot` (`data/model/SessionLiveStatus.kt:62`) with
  `sessions: Map<String, ActiveSessionSummary>` (stored id → runtime id, title, source, lastActive),
  populated by `SessionLiveStatusDecoder.decodeSnapshot` from `ActiveSessionItem` (`ActiveSessionsResponse`
  already carries `id`, `session_key`, `title`, `source`, `last_active`). Existing fields stay, so
  the notification lookup and current tests keep their contract; add decoder tests for the new map.
- **Live status**: the ViewModel reuses `SessionLiveStatusReducer.applyWsEvent` /
  `applySnapshot` / `finishedBetween` — same transitions as History, including the #1642 rule that a
  `session.active_list` "waiting" snapshot must not downgrade a known `WAITING_APPROVAL`/
  `WAITING_CLARIFY`. Tracking starts/stops with the screen lifecycle (like `startLiveStatusTracking`,
  `SessionsViewModel.kt:1887`), subscribes to `ChangeEventHub.events` for `sessions.changed`, and
  polls `session.active_list` + `subagent.roster` every 30 s while visible
  (`LIVE_STATUS_POLL_INTERVAL_MS`), not app-wide.
- **Titles for stored ids missing from the live snapshot** (finished marks, or a request for a
  session that just went idle): one bound REST call `ApiClient.hermesApi.getSessions(limit = 100,
  order = "recent")` (`HermesApiService.kt:208`); fallback title `Session <id first 8>`.
- **Finished**: `SessionAttentionStore.marksFor(scopeKey)` filtered to ids not in live statuses;
  tapping opens the chat, which clears the mark through `SessionAttentionStore.setViewing`
  (`ChatScreen.kt` lifecycle effect).
- **Subagents**: counts come from the single `subagent.roster` call (`LiveWorkRoster.Counts` keyed by
  stored id); a session row shows "N subagents · M background". Expanding a row calls
  `SubagentRepository.listSubagents(runtimeId)` at most once per expansion, concurrency 2, max 5
  expands in flight, merges `SubagentListItem` fields (`goal`, `status`, `model`, `elapsed_seconds`,
  `last_tool`, `tool_count`, `depth`). Unsupported (-32601/null) hides the expand affordance with a
  muted "Not available on this gateway" instead of an error. Rows open the parent chat.
- **Stop turn**: overflow on a `WORKING` row with a known runtime id →
  `HermesWsClient.send(RpcMethods.SESSION_INTERRUPT, SessionInterruptParams(runtimeId))` (same typed
  call as `ChatViewModel.kt:2993`), after a confirm dialog. Disabled when disconnected or runtime id
  unknown; never offered for waiting sessions. Failure shows a snackbar and leaves the row.
- **Refresh** is the only write besides decisions/interrupt; it is read-only RPCs plus the
  reconciler.

### 6.5 Plugin UI and registration

| File | Responsibility | Budget |
| --- | --- | --- |
| `plugin/deck/DeckPlugin.kt` | `HermesPlugin` manifest `id="deck", name="Deck", version="1.0.0"`, one `PluginScreen(id="deck", label="Deck", icon=Icons.Filled.Notifications)` | ~30 lines |
| `plugin/deck/DeckScreen.kt` | `HermesScaffold`, top bar, pull-to-refresh, `LazyColumn` of sections, snackbar host, dialog host, lifecycle start/stop; calls `viewModel(key = "plugin-deck") { DeckViewModel() }` (pattern `FileShareScreen.kt:116`) | ≤ 300 |
| `plugin/deck/DeckViewModel.kt` | `DeckUiState`, intents (allow, deny, approve-all, deny-all, open, stop, expand, refresh), combines hub/source/attention/roster, in-flight keys, snackbars; collaborator interfaces injected via constructor defaults for tests | ≤ 300 |
| `plugin/deck/DeckCards.kt` | Approval/question/credential/working/subagent/finished cards; no business logic; uses `HermesTooltip` for icon actions and shared `Expressive*` button adapters | ≤ 300 |
| `plugin/deck/DeckDialogs.kt` | Bulk confirm list, stop confirm, error/stale dialogs | ≤ 150 |
| `plugin/deck/DeckUiMemory.kt` | Scroll anchor + expanded ids for return-from-chat, cleared on scope change | ~40 |
| `data/attention/*` | §6.1–6.3 (model, registry, tracker, hub, reconciler, transport) | 6 files ≤ 300 each |
| `data/model/SessionLiveStatus.kt`, `data/ws/SessionLiveStatusSource.kt` | additive `ActiveSessionSummary` snapshot map in decoder | small edits |
| `values/strings.xml` | `plugin_deck_*` strings only (never `values-<locale>/`, Weblate owns those) | ~45 strings |
| `plugin/BuiltInPlugins.kt` | add `DeckPlugin` unconditionally so release builds ship it | +1 line |
| `docs/plugins.md` | new "Built-in: Deck" section and note that it contributes one screen, no commands | docs |

Strings use `plugin_deck_*` and are localized via `stringResource` inside the content because
`PluginScreen.label` and `PluginSlashCommand.description` are verbatim
(`docs/plugins.md`, skill). No slash command in v1: `/deck` adds nothing over the drawer entry and
every client command name is a scarce namespace.

---

## 7. Safety, failure and edge cases

| Case | Required behaviour | Guard |
| --- | --- | --- |
| App/profile lock turns on | Plugin screen is denied; any pending tap refuses (`REFUSED`); hub rows not actionable | Existing `ProfileLock` navigation gate + `appLocked` check in handler |
| Profile/connection switch or logout | Registry cleared for the old scope; no rows from one profile shown under another | Scope key + `AuthManager.dataScopeFlow` reset |
| Socket reconnects | Rows dropped on disconnect; replayed open `ServerRequest`s re-register; reconciliation fills `approval.pending` items | Generation pinning + replay dedupe + reconciler |
| Duplicate delivery (legacy `approval.request` + modern `ServerRequest` for same prompt) | One row, server id wins so the answer uses the JSON-RPC response frame | Identity-upgrade merge and closed ids |
| Request answered/cancelled while Deck is open | Row disappears, no stale button remains | Cancel/expire events + answered signal |
| Two surfaces answer the same request | Second one reports stale and removes its card; only one frame is sent | Single-flight set + `postIfOpen` |
| Folder/site payload malformed | Never queued, never offered actions; chat shows its error as today | `parseApprovalKindFields == null` skip |
| Request for a session with no stored id mapped yet | Card shows but "Open" is unavailable until snapshot maps it; decision still valid | Snapshot map + fallback |
| `approval.pending` unsupported / errors | Silent; cards from the event stream still show | Reconciler best-effort |
| `subagent.list`/`subagent.roster` unsupported | Hide/soften subagent UI, no error state | Null/unsupported branch |
| No connection | Status strip shows Offline/Reconnecting; decisions disabled (handler returns DISCONNECTED anyway); snapshot error state if no cache | `HermesWsClient.connectionStatus` |
| Credential prompts | No prompt text on the card or in strings/logs; Open only | Classifier drops preview for credential kinds |
| Large font / RTL | Cards use `FlowRow`/wrapping columns, no fixed-width chip rows | Previews at 1.5 font scale and `ar` |
| Deep link to a deleted/archived session | `openChatSession` still queues the id; chat handles "not found" as today; title falls back to short id | Existing chat behavior |

---

## 8. Testing and verification

### 8.1 Unit tests (CI runs `./gradlew test`, so all are JVM tests unless noted)

- **`PendingRequestRegistryTest`** (moved/expanded): replay does not duplicate; cancel closes only the
  matching id/scope; legacy→server identity upgrade leaves one row and answers via the server id;
  snapshot is ordered by first-seen sequence; closed memory bounded.
- **`PendingRequestTrackerTest`**: classification of approval/folder/site/clarify/sudo/secret/vault
  (credential preview stays null); malformed folder/site skipped; cancel/expire/answered close; scope
  change clears; disconnect clears open rows but not closed memory; generation recorded.
- **`ApprovalActionHandlerTest`** (existing, unchanged behavior after the move): once/deny exact
  request, no `always`/`session`, app lock/scope/generation refusal, queue failure leaves open,
  legacy resolved count. Add one case through the hub path proving the same rules apply to Deck's
  registry instance.
- **`PendingRequestReconcilerTest`**: parses **all** `approval.pending` entries, dedupes known ids,
  ignores errors/unsupported, caps session queries, maps legacy maps identically to chat's
  `parseApprovalMap`.
- **`SessionLiveStatusDecoderTest`** (existing file updated): new `ActiveSessionSummary` map carries
  runtime id/title/source; existing status decoding unchanged.
- **`DeckViewModelTest`** (fake `PendingRequestSource`, `SessionLiveStatusSource`, `LiveWorkRoster`,
  attention store marks, fake interrupt): priority ordering (approvals oldest first, then
  questions/credentials, working urgency, finished); summary counts; decision outcomes
  (SENT/RESOLVED remove; FAILED/DISCONNECTED keep + snackbar; STALE removes); bulk stops on
  disconnect with partial message; reconcile on refresh; subagent expand calls list once; stop turn
  requires confirmation and correct runtime id; roster unsupported hides counts.
- **`DeckPluginTest`**: registration is `PluginRegistration.Accepted`; screen id/label valid; combined
  with release registration (`BuiltInPlugins.all()` includes `DeckPlugin`, no debug-only gate).
- **Compose/Android test** (one focused `androidTest`): card shows Deny/Allow once/Open; a second
  tap while the first is in flight fires no second decision; credential card has no preview text and
  only Open; 48 dp targets at 1.5× font scale. (CI runs the API 34 emulator suite.)

### 8.2 Previews

Stateless card/section previews in `DeckCards.kt` covering light/dark, 320 dp narrow at fontScale
1.5, Arabic, long command/path, long title, and all section states. Rendered headless with the Nix
`android preview` recipe from `AGENTS.md` when available.

### 8.3 Local/CI gates

`./gradlew ktlintFormat ktlintCheck`, `./gradlew checkColorLiterals`, `./gradlew testDebugUnitTest
--tests '*deck*' --tests '*attention*' --tests '*notice*' --tests '*Approval*'`, `./gradlew lintDebug`,
`./gradlew compileReleaseKotlin` (no main-source imports of debug-only code). No raw RPC methods are
added (`RawRpcParamsRatchetTest.BASELINE` stays empty; `subagent.list`, `subagent.roster`,
`approval.pending`, `session.interrupt`, `session.active_list` are all typed `RpcMethods`).
`./gradlew test` must be green, not only `testDebugUnitTest` (CI scope).

**Environment constraints noted from the host:** `/opt/data` had 1.1 GB free (97% used) at plan
time; prior sessions show a Gradle build needs ~1.2 GB free. Before building I will free scratch
space (`app/build`, Gradle transform caches) and report anything else — no backups, branches or
user data are deleted without explicit agreement. A cached Gradle build may need a re-run of
`lintDebug` after freeing space. No device/emulator is attached to this host, so the PR checklist's
"exercised on a device/emulator" box and any screenshot must be completed by the user (or left
explicitly as an unverified gate, not ticked falsely). UI lives under `plugin/deck/` and `data/`,
not `ui/` or `theme/`, so the PR-template media gate does not trigger; a screenshot is still welcome.

---

## 9. Delivery plan (atomic commits, branch `feat/deck-attention-screen`)

Base `feat/files-share-plugin` @ `a692dcea`; rebase onto `main` once PR #1 lands. Each commit is one
logical change with its own test and commit message:

1. `docs(plans): record the deck attention-screen plan` — this file only. *(written and verified
   before any feature code, awaiting approval)*
2. `refactor(attention): share the pending-request model and safety handler` — move
   model/classifier/registry/transport/handler/parser into `data/attention/`; add observable
   snapshot + legacy↔server merge; notification typealiases; existing tests + new registry tests.
3. `feat(attention): capture pending requests across sessions app-wide` — tracker, hub, scope and
   connection lifecycle, start in `HermesControlApp`; tracker tests.
4. `feat(attention): reconcile pending approvals for waiting sessions` — reconciler + all-entry
   parser wiring; reconciler tests.
5. `fix(notification): signal answered for legacy approvals and from chat` — publish both ids,
   hub closes rows, chat retires; signal + hub coordination tests (fixes the existing gap where a
   shade-answered legacy approval leaves the chat card up).
6. `feat(plugin-deck): add the deck with the approval queue` — plugin manifest, screen, ViewModel,
   approval/question/credential cards, strings, `BuiltInPlugins`, `docs/plugins.md`; plugin + VM +
   approval tests, previews, one androidTest. `stop`/bulk are in this commit only if their tests fit
   the same review; otherwise bulk goes with this commit and stop in 8.
7. `feat(plugin-deck): show live sessions, agents and finished work` — snapshot enrichment, live
   reducer wiring, roster/subagent expansion, finished marks, refresh/poll, UI + tests.
8. `feat(plugin-deck): stop a working turn from the deck` — interrupt overflow + confirm + tests.

If any commit grows beyond ~300 lines in a single file, split the state logic into a delegate
(`Deck*Controller`) rather than growing the screen or view model.

**PR (after approval and green CI):**

- Title: `feat(plugin-deck): add a deck for agents, chats and approvals`
- Base `main` (or stacked base note), Type of Change `Feature`, all checklist boxes ticked with
  `N/A: <reason>` where applicable, Summary ≥ 10 chars, Description and How to test ≥ 20 chars, real
  test output in "How to test" with device caveat stated.
- No `Co-Authored-By` / generated trailers; default git authorship; short commit bodies.

---

## 10. Risks and mitigations

| Risk | Mitigation |
| --- | --- |
| Duplicate approval surfaces drift (shade vs Deck) | One `ApprovalActionHandler` and one classifier; notification typealiases compile to the same types; tests cover both registry instances. |
| Missed cancels leave ghost cards | Cancel/expire events, answered signal, snapshot reconciliation via `approval.pending`, and reconnect replay; ghost rows resolve as `STALE` on tap. |
| Snapshot "waiting" downgrades an approval reason | Reuse `SessionLiveStatusReducer`'s #1642-preserving merge; do not hand-roll transitions. |
| Wrong session when opening chat (runtime vs stored id) | Only stored ids from `session_key` are passed to `openChatSession`; runtime ids only go to session-scoped RPCs (`approval.pending`, `subagent.list`, `session.interrupt`). |
| Plugin API is not on `main` | Base is PR #1's branch; rebase after it merges. If the user prefers not to stack, this plan's core layer is base-independent and the screen can be hosted as a built-in screen instead (see question below). |
| Bulk approvals overwhelm / mis-tap | Confirm list, sequential sends, per-item re-validation, only `once`/`deny`, partial-failure message. |
| Disk full breaks Gradle | Report free space first; delete only build outputs/Gradle transforms; no user backups without consent. |
| Foreground service already holds shade notices for the same request | Deck closes both stores on answer; notification service `retireRequestNotifications` still runs on foreground as today. |

---

## 11. Decisions requested

1. **Approve this plan** to begin commit 2 (any changes you want are welcome before code starts).
2. **Delivery base**: stack this on PR #1 `feat/files-share-plugin` as a plugin (recommended, keeps
   the feature reviewable and uses the plugin API that already exists), or hold until #1 merges and
   then build the same screen as a built-in drawer screen on `main`?
3. **Name**: `Deck` / "Command deck" (recommended) or `Triage` — low stakes, one-label change.

_End of plan._
