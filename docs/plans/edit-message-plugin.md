# Plan — in-app plugin: edit a previous user message

Status: proposed. Target repo: `hermes-mobile` (`main`).
Author: maintainers. No feature code exists yet.

---

## 1. What this is

A built-in in-app plugin that lets the user edit a message they already sent and re-run the agent
from that point. Sending the edit replaces the old turn and drops everything after it on the
gateway, so the feature is a **truncating rewind**, not an in-place text fix.

The plugin is the first consumer of a new, additive plugin contribution type:
`PluginChatAction` — a per-user-message action owned by a plugin, rendered by the host in the
existing user-bubble action row. The plugin owns the affordance, the editor and the copy. The host
owns the one dangerous operation (`rewindAndResend`), because WS/session state belongs to
`ChatViewModel`, not to a plugin.

Why a plugin at all: the ask is a plugin, and the chat surface already ships a plugin system with
two contribution types (`docs/plugins.md`). A third type is the smallest seam that lets this feature
live outside `ChatViewModel` while still reaching the transcript.

### Goals

- Long-press-free, discoverable **Edit** action on any of your own confirmed messages in the live
  transcript.
- Editing seeds an editor with the original text; sending it rewinds the gateway to that message and
  resubmits the new text.
- Works on both gateway transports: legacy sidecar (`prompt.submit` truncate params) and
  session-authority (`session.mutate{operation:"rewind"}` + submit).
- The abandoned tail is named before commit, and the commit itself is the only confirmation.

### Non-goals (deliberately cut)

- **No branching UI.** Open WebUI keeps the old turn as a sibling and shows `‹ 1/2 ›`; Hermes
  archives the dropped rows server-side (`active=0`), so there is no second branch to switch to.
  Faking a switcher would be a lie. Recovery of the archived tail is a separate gateway feature.
- **No attachment editing.** v1 hides the action on messages that carry attachments; carrying them
  across a rewind needs its own re-staging design.
- **No editing of clarify/steer/timeline chips.** Only real user turns (`displayKind == null`).
- **No "save without re-running".** Open WebUI has both `Save` and `Send`; the gateway has only the
  rewind, and a local-only edit would silently desync the model's context. One button, labelled
  for what it does.
- **No `/edit` slash command.** The plugin contributes a message action, not a command. `/undo`
  is already taken by `CLIENT_COMMANDS` and must not be shadowed.
- **No wholesale split of `ChatViewModel`** (9,092 lines). New behaviour goes into new files under
  the existing `Chat*Delegate` / `Chat*Controller` pattern (see §6). A 9k-line extraction is a
  separate refactor PR; mixing it in would make this unreviewable and violate
  `CONTRIBUTING.md:25` (one feature per PR).

---

## 2. Prior art

| Product | Trigger | On submit | Tail |
|---|---|---|---|
| **Open WebUI** | pencil icon in the action row under the bubble, hover-revealed, 28 px (`UserMessage.svelte` [S4]) | `Save` mutates in place, no re-run; `Send` creates a sibling with the same `parentId` and regenerates (`Messages.svelte` [S5]) | preserved as a branch, `‹ 1/2 ›` switcher [S2] |
| **opencode** | `/undo` or `Ctrl+X U`; any earlier message → **Revert** (Message Actions) [S13][S14] | **staged**: revert stages, submitting the edited prompt commits, `/redo` cancels [S12] | hidden from the active view, kept in durable history; "not secure erasure" [S12] |
| **Hermes Desktop** (web) | action row → `EditPreviousMessageAction` (`assistant-message.tsx:675,1203`), inline `UserEditComposer` | `prompt.submit` with `truncate_before_row_id` + `confirm_truncate` (`rewind.ts:174-196,266`), interrupt first if busy | archived server-side (`ReplaceMode.ARCHIVE_DROPPED`, `messages.py:106-114`) |

What we take:

- **Pencil-in-the-action-row placement** (Open WebUI, Hermes Desktop) — it is the only placement
  either product uses, and `UserBubble` already owns an action `FlowRow`
  (`UserBubble.kt:209-274`).
- **Name the damage before commit** — our synthesis; opencode's biggest recorded UX failure is an
  invisible pending revert with no boundary marker (issue #55192 [S20]).
- **No dialog at open, one explicit commit** — Open WebUI only confirms its truly destructive
  action (Delete) [S4]. Ours is destructive, so the *send* button is the confirm.
- **Refill the editor with the original text** — both products do; retyping defeats the feature.

What we reject, and why:

- Hover-reveal and 28 px targets (Open WebUI) — no hover on a phone, below the `48dp` rule
  (`DESIGN.md:185`). Ours is an always-visible 48 dp icon in the existing row.
- Leader-key-first interaction (opencode) — no hardware keyboard.
- A `1/2` branch switcher — there is no branch to switch to (§1).

---

## 3. What the gateway can actually do

Two transports, **different mechanisms**, confirmed in `/opt/hermes`:

| route | rewind expressed as | source |
|---|---|---|
| legacy sidecar (`tui_gateway`) | `prompt.submit` **carries** `truncate_before_row_id` + `confirm_truncate` | `tui_gateway/methods_prompt.py:725-726,856` |
| session authority (`gateway/`) | `session.mutate{operation:"rewind", payload:{target_message_id}}` **then** a plain submit; truncate keys are refused `4001` | `gateway/session_controls.py:837,901-905,922` |

Desktop bridges the two: `splitRewindSubmit` converts `truncate_before_row_id` into a `rewind`
mutation (`apps/desktop/src/api/canonical-protocol.ts:159-181`).

Facts that shape the design:

- **Rows after the cut are archived, not deleted** — `active=0`, still on disk and in FTS
  (`persistence/sqlite/conversation/_store/messages.py:650-716`). Survivors matching the
  replacement keep their row ids; only a divergent suffix is re-inserted (`:701-707,714`).
- **The submit needs an idle session.** A truncating submit while a turn runs returns
  `4009 session busy` instead of queueing (`methods_prompt.py:930-944`). Desktop interrupts first
  (`rewind.ts:339-345`) and retries through a 6 s / 150 ms busy gate (`utils.ts:281-282,390-406`).
- **The response carries no transcript**, only `status`, `user_row_id`, and — when
  `rebind_survivor_row_ids` is sent — an old→new row-id map (`methods_prompt.py:596-607,1010`).
- **`source_text` is not a gateway param.** It is a desktop-local field used to resolve a row id by
  exact content match when the bubble lost its id (`rewind.ts:284`).
- **`session.undo` cannot address message *k*** — idle only, last turn only, never resubmits
  (`tui_gateway/methods_session.py:1907-1929`). That is why `/undo` is not reused.
- **`fork_after_row_id` is a vendored artefact** — the server never emits it
  (`tui_gateway/contracts/sessions.py:496-499`, handler `methods_session.py:1904`).

Contract delta — all 7 truncate fields are already in Mobile's vendored
`app/src/test/resources/gateway-contract/openrpc.json:35914-35986` and absent from the Kotlin
`PromptSubmitParams` (`SessionPrompt.kt:50-58`). `PromptSubmitResult` (`:81-85`) is also missing
`user_row_id` and the survivor fields. So the contract test does not need a snapshot bump for the
legacy route; the Kotlin DTO does need the fields.

Refusal matrix to handle (`§9`): `4004` bad id, `4009` busy, `4018` stale/not-a-user-row,
`4028` empty cut, `4029` missing consent, `4030` ordinal disagreement, `4090` ownership,
`5008` truncation write failed. `4033` (deep cut) exists but is **warn-only** in this build
(`DEEP_TRUNCATE_ENFORCED = False`, `methods_prompt.py:455`), so the client must warn, not rely on
the server refusing.

---

## 4. UX

### 4.1 Entry point

An always-visible pencil `IconButton` in the existing `UserBubble` action `FlowRow`
(`UserBubble.kt:209-274`), before the copy button, `48dp` hit target, `contentDescription` from
`strings.xml`. Shown only when:

- the row is a real user turn (`displayKind == null`),
- it has a durable row id (`serverRowId != null`, or derivable from `rest-<session>-<row>`),
- it carries no attachments (v1),
- the transcript is live (not the historical timeline view),
- no turn is currently live,
- the profile lock is off (`ProfileLock`).

The plugin owns that predicate (`appliesTo`), so the rule lives in one testable place rather than in
`UserBubble`.

### 4.2 Editor sheet

`ModalBottomSheet`, opened by the action, content supplied by the plugin:

```
┌────────────────────────────────────────────┐
│  Edit message                              │
│  ┌──────────────────────────────────────┐  │
│  │ <original text, caret at end>        │  │
│  └──────────────────────────────────────┘  │
│  ⚠ This replaces this message and removes  │
│    4 later messages (2 replies, 1 tool     │
│    call). Tool actions already taken are   │
│    not undone.                             │
│                                            │
│              [ Cancel ]  [ Save & rerun ]  │
└────────────────────────────────────────────┘
```

- Editor is a `BasicTextField`/`TextField` seeded with the message text, auto-focused, `sp` text
  (`DESIGN.md:206`).
- The impact card is always visible, not a dialog: exact counts, plus the "tool actions already
  taken are not undone" caveat (copied from opencode's snapshot docs [S12]).
- `Save & rerun` disabled while blank or while a request is in flight; label names the re-run, not
  just "Save" (Open WebUI's two-mode ambiguity is the warning).
- Cancel/Escape closes without a write.

### 4.3 After send

1. Sheet closes immediately; the anchor keeps its text until the gateway answers (optimistic state:
   messages after the anchor dim out / are removed per §7 step 4).
2. Success: the transcript shortens to the anchor, the edited text appears as the user turn, and the
   agent streams a fresh reply — the ordinary live path, no special rendering.
3. Refusal: transcript restored, one snackbar with the server's own sentence (`onShowMessage`,
   `TranscriptActions:111`). No silent failure.

No UNDO affordance: the rows are archived server-side and there is no gateway call to bring them
back. Saying "Undo" and doing nothing would be worse than not offering it.

---

## 5. Architecture

```
PluginChatAction (plugin pkg, data only)
        │  appliesTo / content
        ▼
PluginRegistry ──chatActions (StateFlow already exists)
        │
        ▼
ChatScreen ──► PluginChatActionSheet   (host UI: filter + sheet)
        │                 │ scope.rewindAndResend(text)
        │                 ▼
        │        ChatViewModel.editMessage(...)      ← ~10 lines, delegates
        │                 │
        │                 ▼
        │        ChatMessageEditDelegate             (orchestration, ≤300 lines)
        │           ├─ RewindPrompt (interface)       ← DIP seam
        │           │     ├─ TruncatingRewindPrompt   (legacy: prompt.submit + truncate)
        │           │     └─ AuthorityRewindPrompt    (mutate{rewind} + submit)
        │           ├─ ChatTranscriptEditor (truncate local list + Room + receipts)
        │           └─ notice sink
        └─► UserBubble(action = …) — 1 icon, no logic
```

### SOLID, concretely

- **SRP** — one file per reason to change: transport (`RewindPrompt` impls), orchestration
  (`ChatMessageEditDelegate`), local transcript surgery (`ChatTranscriptEditor`), editor UI
  (`EditMessageSheet`), plugin declaration (`EditMessagePlugin`).
- **OCP** — the new capability arrives as a new contribution *type*; existing plugins, `UserBubble`
  call sites and `TranscriptActions` construction sites keep working (new parameter is defaulted).
- **DIP** — the delegate depends on `RewindPrompt` and a narrow `TranscriptEditor` interface, not on
  `HermesWsClient` or `ChatUiState`.
- **ISP** — `PluginChatActionScope` exposes four things (`message`, `impact`, `close`,
  `rewindAndResend`); the plugin never sees `ChatViewModel`, the WS client or `ChatMessage`.
- **LSP** — both `RewindPrompt` implementations return the same `RewindOutcome` for the same
  refusals; the authority route's extra failure (compacted target) maps onto `Refused`, not onto a
  new branch the caller must know about.

### File budget (each new/changed file ≤300 lines)

| File | Lines (est.) | Purpose |
|---|---|---|
| `plugin/PluginChatAction.kt` | 90 | `PluginChatAction`, `PluginChatMessage`, `PluginChatActionScope`, `PluginRewindImpact`, `PluginRewindOutcome` |
| `plugin/PluginRegistry.kt` | 179 → 205 | validate chat-action ids: pattern, unique per plugin |
| `plugin/edit/EditMessagePlugin.kt` | 60 | manifest + `appliesTo` + sheet wiring |
| `plugin/edit/EditMessageSheet.kt` | 170 | editor + impact card + buttons |
| `plugin/edit/EditMessagePluginTest.kt` | 70 | predicate matrix |
| `ui/chat/ChatMessageEditDelegate.kt` | 240 | interrupt-if-busy, send, retry, reconcile, notices |
| `ui/chat/ChatTranscriptEditor.kt` | 120 | cut local list, Room, receipts, history refresh |
| `ui/chat/RewindPrompt.kt` | 120 | interface + legacy truncating impl |
| `ui/chat/RewindPromptAuthority.kt` | 110 | authority impl (mutate{rewind} + submit) |
| `ui/chat/PluginChatActionSheet.kt` | 100 | filter by lock/predicate, sheet host |
| `ui/chat/UserBubble.kt` | 302 → ~318 | one icon + two params |
| `ui/chat/fullbleed/FullBleedChatList.kt` | 709 → ~715 | pass-through |
| `ui/chat/fullbleed/TranscriptUiState.kt` | 119 → ~124 | one defaulted `TranscriptActions` param |
| `ui/chat/ChatScreen.kt` | 1564 → ~1580 | wire action + sheet |
| `data/ws/contract/SessionPrompt.kt` | 85 → ~110 | truncate fields + result fields |
| `data/ws/WsTransport.kt` | +35 | `sendRewindPrompt(...)` passing the truncate block |
| `data/ws/RpcChannel.kt` | +1 | `SESSION_MUTATION_REWIND` in `isMutationMethod` (`:735-747`) |
| `data/ws/SessionMutations.kt` | 302 → ~330 | `operation:"rewind"` mapping (mirror branch, `:95-110`) |

`ChatViewModel.kt` grows by ~10 lines: one public `editMessage(...)` that constructs the delegate.
Nothing else goes into the 9k-line file.

---

## 6. Plugin API (the new contract)

```kotlin
// plugin/PluginChatAction.kt
class PluginChatAction(
    val id: String,                       // ID_PATTERN, unique within the plugin
    val icon: ImageVector,
    val label: @Composable () -> String,   // composable so a built-in can use stringResource
    val appliesTo: (PluginChatMessage) -> Boolean,
    val content: @Composable (PluginChatActionScope) -> Unit,
)

class PluginChatMessage(
    val rowId: Long?,        // durable SQLite row id; null = not editable
    val text: String,
    val displayKind: String?,
    val hasAttachments: Boolean,
    val isLiveTranscript: Boolean,
)

data class PluginRewindImpact(val removedMessages: Int, val removedTurns: Int, val toolCalls: Int)

class PluginChatActionScope(
    val message: PluginChatMessage,
    val impact: PluginRewindImpact,
    val close: () -> Unit,
    val rewindAndResend: suspend (text: String) -> PluginRewindOutcome,
)

sealed interface PluginRewindOutcome {
    data object Sent : PluginRewindOutcome
    data class Refused(val notice: String) : PluginRewindOutcome
    data class Unavailable(val notice: String) : PluginRewindOutcome
}
```

`HermesPlugin` gains `val chatActions: List<PluginChatAction> get() = emptyList()`.

Decisions:

- **`PLUGIN_API_VERSION` stays `1`.** The repo rule is "bump on a breaking change"
  (`HermesPlugin.kt:6-7`, `PluginRegistry.kt:77-79`) and this is additive; existing compiled-in
  plugins are unaffected.
- **`label` is a composable lambda** because `DESIGN.md:187` requires localized labels and a
  plugin cannot reach `stringResource` from a plain `String`. Cost: the registry cannot reject a
  blank label at registration (it would have to run composition). The host therefore falls back to
  a generic localized string if `label()` is blank, and this is documented in `docs/plugins.md`.
- **`PluginChatMessage` carries primitives, not `ChatMessage`**, so the plugin API does not leak
  `ui.chat` internals.
- **The registry validates ids only** (`ID_PATTERN`, unique within the plugin, no duplicate action
  id) and keeps its all-or-nothing rejection contract (`PluginRegistry.kt:69-121`).
- Profile lock is enforced by the **host** when building the action list, not by each plugin:
  `ProfileLock.isLocked` → no plugin message actions. Mirrors the screen/command rule
  (`docs/plugins.md:58-59`).

---

## 7. Flow, step by step

1. `FullBleedChatList` renders `ChatTurn.User` (`:348-383`) → `renderUserBubble` (`:682-709`) →
   `UserBubble(… onAction = …)`.
2. Tap → `ChatScreen` sets `activeChatAction = action to message`, opens
   `PluginChatActionSheet`.
3. Sheet computes `impact` from the transcript (`messages` after the anchor: counts of rows,
   user turns, `role == TOOL`), builds the scope, renders `action.content(scope)`.
4. User taps **Save & rerun** → `rewindAndResend(text)`:
   1. `ChatMessageEditDelegate.edit(anchor, text)`.
   2. If a turn is live or an interrupt landed <3 s ago → `session.interrupt`, wait for the
      `stopped`/idle signal, then proceed (desktop parity: `rewind.ts:339-345`).
   3. `RewindPrompt.submit(...)`:
      - legacy: `prompt.submit` with `truncate_before_row_id`, `confirm_truncate=true`,
        `confirm_empty_truncate` when the anchor is the first turn, and
        `rebind_survivor_row_ids` = surviving user row ids.
      - authority: `session.mutate{operation:"rewind", payload:{target_message_id}}`, then a plain
        `prompt.submit`.
   4. On success: `ChatTranscriptEditor.cutFrom(anchor)` — drop messages at/after the anchor from
      `ChatUiState.messages`, delete the same rows from Room (`ChatMessageDao.deleteCanonicalIds`
      or `replaceCanonicalHistory`), retire receipts for dropped rows, re-persist the edited user
      turn from `user_row_id`.
   5. The new reply arrives on the existing streaming path; no special-case rendering.
   6. On refusal: leave the transcript untouched (nothing was cut locally), map the code to a
      sentence, return `Refused`.
5. Sheet closes; outcome → snackbar (success is silent; refusals are not).

Optimistic-cut ordering: cut only **after** the RPC is accepted. Desktop cuts optimistically and
rolls back (`index.ts:1464-1490`); we cut on the answer because Mobile already renders pending
receipts separately (`messagesWithoutUnconfirmedReceipts`) and a rollback path is extra code for a
sub-second window.

---

## 8. Refusal handling

| code / condition | UI | retry |
|---|---|---|
| `4009` session busy | interrupt, then retry once through the busy gate (6 s / 150 ms) | yes, bounded |
| `4018` target no longer in history | "That message is no longer in the session. Pull to refresh." + refresh history | no |
| `4029` missing `confirm_truncate` | impossible (always sent) — surfaces as a bug snackbar | no |
| `4028` empty cut | only when the anchor is the first turn; send `confirm_empty_truncate` on the retry of that case | once |
| `4030` ordinal disagreement | not applicable (row-id route only) | — |
| `4033` deep cut | **not enforced** server-side; we warn in the impact card instead | — |
| `4004`/`4029` on an old backend | retry once without `confirm_deep_truncate` (desktop parity `rewind.ts:373-396`) | once |
| `4090` ownership | "Another gateway owns this session." | no |
| `5008` truncation write failed | "The gateway could not rewrite history; nothing was changed." | no |
| authority `invalid_params` (compacted target) | "This message was compacted away and cannot be reached." | no |
| no connection | `Unavailable`, action still retryable | manual |

---

## 9. Tests

Unit (JVM, no Android SDK needed):

- `EditMessagePluginTest` — predicate matrix: null row id, `displayKind`, attachments, historical,
  live turn, lock.
- `PluginRegistryTest` (extend) — chat-action id pattern, duplicate id, blank-ish content tolerated,
  a throwing `chatActions` getter rejects the whole plugin.
- `ChatPromptProtocolTest` (extend) — serialized `prompt.submit` carries
  `truncate_before_row_id`/`confirm_truncate` and **no** truncate keys on the authority route;
  `PromptSubmitResult` parses `user_row_id` + `survivor_row_id_map`.
- `ChatMessageEditDelegateTest` — busy → interrupt → retry; `4018` → refresh + no local cut;
  success → cut exactly at the anchor (not one row late); authority route → mutate then submit.
- `ChatTranscriptEditorTest` — cut drops the anchor and tail, keeps the prefix, retires receipts,
  is idempotent, uses `FakeChatMessageDao`.
- `TranscriptUiStateTest` (extend) — the new defaulted `TranscriptActions` param keeps existing
  construction sites compiling.

Instrumented (only real interaction):

- `ChatScreenTest` — long-press-free pencil visible on a user bubble, sheet opens, `Save & rerun`
  disabled on blank, cancel writes nothing.

Gates per `CONTRIBUTING.md:135-141`: `./gradlew ktlintFormat ktlintCheck checkColorLiterals
testDebugUnitTest lintDebug compileReleaseKotlin`, plus `connectedDebugAndroidTest` where the
emulator is available. `GatewayContractTest` / `GatewayRouteContractTest` must stay green without a
snapshot bump (fields already vendored).

---

## 10. Docs and skill deliverables

1. `docs/plugins.md` — **already rewritten** as a current-API authoring guide (single `docs(plugins)`
   commit): contribution table, registry rule table, strings/localization limits, the ≤300-line rule,
   testing commands, and a fix for the old claim that "release builds ship no plugins" (they do —
   `BuiltInPlugins.kt:11`). The chat-action row and section land with the feature, not before: the
   page says explicitly that `PluginChatAction` is planned.
2. `docs/plans/edit-message-plugin.md` — this file.
3. Hermes skill `hermes-mobile-plugins` (profile skill, not repo) — **installed**. Covers where a
   plugin lives, registration, validation rules, reserved names, CI gates, the ≤300-line rule, and
   the pitfalls. It states that chat actions are planned and must not be documented as shipped.


---

## 11. Landing

Branch `feat/edit-message-plugin`, PR → `main`, squash-merged after green **CI Summary**. Atomic
commits, subject ≤72 chars, ≤2-line body, no AI authorship (`AGENTS.md:306`):

```
feat(plugin-api): add chat actions to the plugin API
test(plugin-api): cover chat action validation
feat(plugin-edit): add the edit-message plugin and its sheet
feat(chat): carry truncate fields on prompt.submit
feat(chat): rewind a turn through the edit delegate
feat(chat): render plugin chat actions in the user bubble
feat(chat): support rewind on session-authority gateways
docs(plugins): document chat actions and the edit plugin
docs(plans): record the edit-message plugin plan
fix(plugin-edit): register the plugin for release builds
```

- `main` must be rebased onto before merge (`CONTRIBUTING.md:38`).
- **Screenshots are required**: the change touches `ui/chat/**`, which the template bot's path
  regex treats as UI (`check_pr_template.py:37-39`). A device/emulator run of the flow must be
  recorded — a green APK is not behavioural verification (`CONTRIBUTING.md:140`).

---

## 12. Risks and open questions

1. **Two transports, one feature.** The authority route needs a `rewind` mutation Mobile does not
   map today (`SessionMutations.kt:57-134`). If it slips, the fallback is to hide the action on
   authority gateways (`wsClient.sessionAuthority`) rather than ship a button that always 4001s —
   a visible loss, not a silent one. Decide before the PR, not during review.
2. **`rebind_survivor_row_ids` semantics** — survivors usually keep their ids, but a divergent
   prefix gets new ones (`messages.py:701-707,714`). If the local cut trusts stale ids, the next
   edit 4018s. Mitigation: send the rebind list and apply the returned map; a test covers it.
3. **Local Room truncation** — `ChatMessageEntity` has no `server_row_id` column; identity lives in
   `id`/`rest_id` as `rest-<session>-<row>` (`ChatMessageMapper.kt`). The cut must match on that
   canonical order, not on list position.
4. **A queued prompt behind the anchor** — desktop drops abandoned todos/background rows
   (`index.ts:1464-1478`); Mobile has no equivalent helpers today. v1 leaves gateway-side state
   alone and documents it.
5. **The plugin API's composable `label`** is unusual for a registry that reads contributions once.
   Alternative: `labelRes: Int?` for built-ins. Chosen trade-off is stated in §6; revisit if a
   runtime-loaded plugin ever exists (`docs/plugins.md:101-115` says it does not).

---

## 13. Verification checklist for the implementer

- [ ] `./gradlew ktlintFormat ktlintCheck checkColorLiterals lintDebug compileReleaseKotlin test`
- [ ] `PluginRegistryTest`, `EditMessagePluginTest`, `ChatPromptProtocolTest`,
      `ChatMessageEditDelegateTest`, `ChatTranscriptEditorTest` green
- [ ] Edit on a **legacy** gateway: message 1 of 5 → transcript keeps only the edit, agent re-runs
- [ ] Edit on a **session-authority** gateway: same, via `session.mutate{rewind}`
- [ ] Edit while a reply is streaming → interrupt, then rewrite
- [ ] Edit the **first** message → empty-transcript confirm path
- [ ] Edit a message whose row was archived by compaction → clear refusal, no local damage
- [ ] Profile lock on → action absent
- [ ] RTL locale + 200% font scale → row and sheet still readable, 48 dp targets
- [ ] Screenshots + observed behaviour recorded in the PR body

---

## 14. Post-implementation correction — row-id resolution

§4.1 assumed the bubble already knows its durable row id. It does not: the session authority persists
the client `submission_id` instead of returning `user_row_id` on `prompt.submit`, so a just-sent
bubble has no id until a REST merge. The action is now offered whenever the message is *addressable
or resolvable* (known id, send receipt, or submission id), and the host resolves the row from the
newest page by `submission_id` **before** stopping the turn. A rewrite rebinds the anchor to the
replacement row (legacy ack `user_row_id`; authority submission id) so the next edit never targets
the archived row. The "no turn is currently live" rule in §4.1 was already removed in `403c8e5c`.

## Sources

- Hermes Desktop edit flow: `apps/desktop/src/components/assistant-ui/thread/user-edit-composer.tsx`,
  `.../use-prompt-actions/index.ts:1430-1554`, `.../use-prompt-actions/rewind.ts:174-196,266-432`,
  `apps/desktop/src/api/canonical-protocol.ts:159-181`.
- Gateway: `tui_gateway/methods_prompt.py:339-350,380-439,505-533,596-607,930-1010`,
  `gateway/session_controls.py:901-905`,
  `persistence/sqlite/conversation/_store/messages.py:650-744`.
- Mobile: `plugin/HermesPlugin.kt`, `plugin/PluginRegistry.kt`, `ui/chat/UserBubble.kt:209-274`,
  `ui/chat/fullbleed/FullBleedChatList.kt:348-383,682-709`,
  `ui/chat/fullbleed/TranscriptUiState.kt:101-119`, `ui/chat/ChatViewModel.kt:3988-4190,5509-5531`,
  `data/ws/contract/SessionPrompt.kt:50-85`, `data/ws/SessionMutations.kt:95-110`,
  `data/ws/RpcChannel.kt:735-747`.
- Open WebUI [S2] https://docs.openwebui.com/features/chat-conversations/chat-features/ ·
  [S4] https://raw.githubusercontent.com/open-webui/open-webui/main/src/lib/components/chat/Messages/UserMessage.svelte ·
  [S5] https://raw.githubusercontent.com/open-webui/open-webui/main/src/lib/components/chat/Messages.svelte
- opencode [S12] https://opencode.ai/docs/snapshots/ ·
  [S13] https://opencode.ai/docs/cli/tui/ ·
  [S14] https://opencode.ai/docs/cli/keybinds/ ·
  [S20] https://github.com/anomalyco/opencode/issues/55192
