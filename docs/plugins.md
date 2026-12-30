# In-app plugin system

Hermes Mobile can be extended from inside the app with plugins. A plugin adds drawer screens and
slash commands without touching `ScreenRegistry`, `Navigation.kt` or the chat view model.

This is not the **Plugins** screen. That screen manages Hermes *Agent* plugins on the server. The
plugins described here run in the Android app.

## What a plugin can do

| Contribution | Where it shows up | Runs |
| --- | --- | --- |
| `PluginScreen` | Drawer, under the **App plugins** header | In the app |
| `PluginSlashCommand` | Composer suggestions and `/name args` | In the app, nothing is sent to the gateway |

## Writing a plugin

```kotlin
object MyPlugin : HermesPlugin {
    override val manifest = PluginManifest(id = "my_plugin", name = "My plugin", version = "1.0.0")

    override val screens = listOf(
        PluginScreen(id = "home", label = "My plugin", icon = Icons.Filled.Science) { scope ->
            HermesScaffold(title = { Text("My plugin") }, navigationIcon = NavIcon.Menu(scope.openDrawer)) { /* ... */ }
        },
    )

    override val slashCommands = listOf(
        PluginSlashCommand(name = "echo", description = "Repeat the text back") { call ->
            PluginCommandResult.Reply(call.args)
        },
    )
}
```

Register it with `PluginRegistry.register(MyPlugin)`, or add it to `BuiltInPlugins.all()` so the
application class registers it at startup. `plugin/sample/SamplePlugin.kt` is a working reference. It is
registered in debug builds only; release builds ship no plugins.

### Rules the registry enforces

Registration is all-or-nothing. A plugin that breaks any rule is rejected with a reason and leaves no
partial state.

- Plugin and screen ids match `[a-z][a-z0-9_]{0,31}`, optionally dot-separated (`com.example.demo`).
- Command names are lowercase, written without the slash, and match `[a-z][a-z0-9_-]{0,31}`.
- No duplicate plugin id, screen id within a plugin, or command name across plugins. The first plugin
  registered keeps a contested name.
- Commands the app handles itself, and the blocked desktop-only commands, cannot be claimed. See
  `SLASH_COMMANDS_RESERVED`.
- `apiVersion` must not be newer than `PLUGIN_API_VERSION`.

### Behavior worth knowing

- **Built-in first.** `SlashCommandDispatcher` matches its own commands before it asks the registry.
  A plugin command wins over a *gateway* command of the same name, because the app cannot know the
  gateway's catalog at registration time. Pick distinctive names.
- **Profile lock.** Plugin screens and commands are off while a profile lock is on. The lock denies
  anything not on its allow list, and plugins are not on it.
- **Failure handling.** A command that throws becomes a `Failed` reply in the transcript. A screen
  that throws while composing crashes the app, like any other screen. Plugins are trusted code, not a
  sandbox.
- **Unregistered screens.** If a plugin is unregistered while its screen is on the back stack, the
  host shows an empty state instead of crashing.

## Built-in: files download & share (`files`)

`FileSharePlugin` (`app/src/main/java/com/m57/hermescontrol/plugin/files/`) adds a **Files share**
drawer entry that lists the gateway's managed files. Each row has two actions:

- **Save** — MediaStore `Downloads/Hermes` on API 29+, a SAF create-document picker on API 26-28.
- **Share** — `ACTION_SEND` over a `FileProvider` cache URI.

**Fuzzy search.** A search bar above the listing filters the current directory client-side by file
name or full path: a case-insensitive substring match, falling back to an in-order character
subsequence (`fuzzyMatch` in `FileShareScreen.kt`). The `..` row is hidden while a query is active,
a no-match state offers to clear the search, and pull-to-refresh clears the filter before reloading.
It is deliberately a client-side filter over the already-loaded listing — the gateway only serves
per-directory listings, so the search covers the visible folder, not the whole tree.

Bytes are streamed by `GatewayFileClient.fetch` into `cacheDir/shared_files/` and handed to
`MediaExportHelper`, so no whole-file `ByteArray` is ever allocated. That differs from the built-in
Files screen, which opens files through the base64 `GET /api/files/read` response.

The screen is subject to the same profile lock as any other plugin screen, and the plugin is
registered for both debug and release builds by `BuiltInPlugins`.

## Built-in: deck (`deck`)

`DeckPlugin` (`app/src/main/java/com/m57/hermescontrol/plugin/deck/`) adds a **Deck** drawer entry
with one screen and no slash commands. It shows, in order:

1. **Needs a decision** — open approvals across every session, oldest first, answerable inline with
   **Allow once** / **Deny** under the same safety rules as the notification action (exact request
   id, scope and socket generation checks, app lock refusal, `once`/`deny` only, `all=false`), plus
   clarify and credential prompts that deep-link into their chat. Bulk actions answer only
   `once`/`deny` behind a confirmation listing every request.
2. **Working now** — live sessions from `session.active_list` + WS events, `subagent.roster` counts,
   an expandable `subagent.list` roster, and an overflow **Stop turn** (`session.interrupt`).
3. **Finished while you were away** — `SessionAttentionStore` DONE/FAILED marks, cleared on open.

Pending rows come from `PendingRequestHub` (`data/attention/`), an app-wide registry separate from
the notification coordinator (which is cleared whenever the app returns to the foreground). It
tracks `ServerRequest` and legacy approval events across all sessions and reconciles waiting sessions
with `approval.pending` on refresh. Answering from the deck closes the matching notification mirror
and publishes an "answered" signal so open chats retire their cards. The plugin contributes one
screen, no commands, and is subject to the profile lock like any plugin.

## Design

```
HermesPlugin ──register──▶ PluginRegistry (StateFlow<List<RegisteredPlugin>>)
                                │
        ┌───────────────────────┼─────────────────────────┐
        ▼                       ▼                         ▼
 Drawer ("App plugins")   entry<PluginScreenKey>    SlashCommandDispatcher
 Navigation.kt            PluginScreenHost          isPluginCommand → SlashResult.Plugin
                                                    ChatViewModel.runPluginCommand
```

- **One navigation key.** `PluginScreenKey(pluginId, screenId)` is a single `@Serializable NavKey`, so
  Navigation3 needs no per-plugin serializer and the back stack can hold plugin screens.
- **Primary screens.** `NavigationController.isPrimaryScreen` treats a registered plugin screen like a
  drawer screen: it replaces the stack with `[Chat, screen]`.
- **Registry is a singleton `object`**, like `ProfileLock` and `NavigationController`. Tests call
  `PluginRegistry.clear()`.
- **No new dependencies, no manifest changes, no permissions.**

## Out of scope: runtime-loaded plugins

Loading plugins that were not compiled into the app (a separate APK, a dex file, or a script) is a
different problem, and should be a separate PR that builds on this API. Open questions for it:

- **Trust.** Loaded code runs with the app's permissions and can read the stored credentials. Any
  option needs an explicit install step, a signature or pinned-hash check, and a clear warning.
- **Mechanism.** A separate APK bound over AIDL isolates the process and the permissions, but
  composable screens cannot cross a process boundary. A script engine can host simple screens
  described as data, at the cost of a UI schema to maintain. In-process dex loading allows full
  Compose but has no isolation, and Play and F-Droid policy may restrict it.
- **Contract.** `PLUGIN_API_VERSION` and `PluginManifest.apiVersion` exist now so that loaded plugins
  can be refused when they target a newer API.
- **Lifecycle.** `PluginRegistry.unregister` and `PluginScreenHost`'s missing-plugin state already
  cover removal at runtime.

## Testing

- `PluginRegistryTest`: validation, duplicates, reserved names, execution, cancellation.
- `SlashCommandDispatcherTest`: routing and precedence, including that every entry in
  `CLIENT_COMMANDS` is answered before plugin lookup.
- `ProfileLockTest`: plugin screens and commands are denied while locked.

Run them with `./gradlew testDebugUnitTest --tests '*plugin*'`.
