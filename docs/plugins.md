# In-app plugin system

Hermes Mobile can be extended from inside the app with plugins. A plugin adds drawer screens, slash
commands and chat actions without touching `ScreenRegistry`, `Navigation.kt` or the chat view model.

This is not the **Plugins** screen. That screen manages Hermes *Agent* plugins on the server. The
plugins described here run in the Android app.

## What a plugin can do

| Contribution | Where it shows up | Runs |
| --- | --- | --- |
| `PluginScreen` | Drawer, under the **App plugins** header | In the app |
| `PluginSlashCommand` | Composer suggestions and `/name args` | In the app, nothing is sent to the gateway |
| `PluginChatAction` | The action row of a user bubble in the live transcript | In the app; the host performs the rewrite |

Chat actions are hosted by the chat screen: the plugin owns the icon, label, predicate and sheet,
and the host owns the dangerous operation. A just-sent message may not carry a gateway row id yet
(the session authority persists the client `submission_id` instead of returning `user_row_id`), so
`PluginChatMessage.rowId` can be null while `canEdit` is true — the host resolves the id on commit.
The design is in [`plans/edit-message-plugin.md`](plans/edit-message-plugin.md).

## Writing a plugin

```kotlin
object MyPlugin : HermesPlugin {
    override val manifest = PluginManifest(id = "my_plugin", name = "My plugin", version = "1.0.0")

    override val screens = listOf(
        PluginScreen(id = "home", label = "My plugin", icon = Icons.Filled.Science) { scope ->
            HermesScaffold(
                title = { Text("My plugin") },
                navigationIcon = NavIcon.Menu(scope.openDrawer),
            ) { /* loading / error / empty branches, then content */ }
        },
    )

    override val slashCommands = listOf(
        PluginSlashCommand(name = "echo", description = "Repeat the text back") { call ->
            PluginCommandResult.Reply(call.args)
        },
    )
}
```

Every contribution is optional, and the getters are read once at registration (`HermesPlugin.kt`),
so they must be cheap and side-effect free.

Register the plugin with `PluginRegistry.register(MyPlugin)`, or add it to `BuiltInPlugins.all()` so
the application class registers it at startup. `plugin/sample/SamplePlugin.kt` is a working
reference; it is registered in debug builds only. `plugin/files/` is the release-build reference.

### Rules the registry enforces

Registration is all-or-nothing. A plugin that breaks any rule is rejected with a reason and leaves
no partial state.

| Rule | Rejected when |
| --- | --- |
| Plugin and screen ids match `[a-z][a-z0-9_]{0,31}`, optionally dot-separated (`com.example.demo`) | An id does not match |
| The plugin name is not blank | It is blank |
| `apiVersion` is between 1 and `PLUGIN_API_VERSION` | Older than 1, or newer than the app supports |
| Command names are lowercase, written without the slash, and match `[a-z][a-z0-9_-]{0,31}` | A name does not match |
| Screen ids and command names are unique inside the plugin | A duplicate |
| No plugin id, and no command name, is already registered | The id exists, or a name belongs to another plugin |
| No command is in `SLASH_COMMANDS_RESERVED` | `/name` is handled by the app or blocked |
| Contribution getters do not throw | A getter throws while being read |

The first plugin registered keeps a contested name (`PluginRegistry.kt`). Screen ids are namespaced
by the plugin id, so a screen called `home` in two plugins does not collide.

### Behavior worth knowing

- **Built-in first.** `SlashCommandDispatcher` matches its own commands before it asks the registry.
  A plugin command wins over a *gateway* command of the same name, because the app cannot know the
  gateway's catalog at registration time. Pick distinctive names.
- **Profile lock.** While a profile lock is on, the drawer hides plugin screens (`Navigation.kt`) and
  `ProfileLock.allowsSlashCommand` refuses plugin commands. Plugins are not on the lock's allow list.
- **Failure handling.** A command that throws becomes a `Failed` reply in the transcript. A screen
  that throws while composing crashes the app, like any other screen. Plugins are trusted code, not
  a sandbox.
- **Unregistered screens.** If a plugin is unregistered while its screen is on the back stack, the
  host shows an empty state instead of crashing (`PluginScreenHost.kt`).

### Strings

User-facing text inside a screen or command runs through `stringResource`, with keys namespaced
`plugin_<id>_*` in `app/src/main/res/values/strings.xml` (see `plugin_files_*`). Do not add
`values-<locale>/` files — translations are managed on Weblate.

`PluginScreen.label` and `PluginSlashCommand.description` are plain strings shown verbatim: there is
no localization hook, and the built-in `files` plugin passes a literal. Keep the screen content
localized and pick a label that reads acceptably in every locale.

### Keeping files small

A plugin file stays at or under 300 lines. When a screen or its view model grows past that, split
behavior out: the composable keeps layout, a delegate or controller owns the state transition. The
chat package already does this (`ChatClarifyDelegate`, `ChatSearchController`,
`ChatStreamingController`).

## Built-in: files download & share (`files`)

`FileSharePlugin` (`app/src/main/java/com/m57/hermescontrol/plugin/files/`) adds a **Files share**
drawer entry that lists the gateway's managed files. Each row has two actions:

- **Save** — MediaStore `Downloads/Hermes` on API 29+, a SAF create-document picker on API 26-28.
- **Share** — `ACTION_SEND` over a `FileProvider` cache URI.

Bytes are streamed by `GatewayFileClient.fetch` into `cacheDir/shared_files/` and handed to
`MediaExportHelper`, so no whole-file `ByteArray` is ever allocated. That differs from the built-in
Files screen, which opens files through the base64 `GET /api/files/read` response.

The screen is subject to the same profile lock as any other plugin screen, and the plugin is
registered for both debug and release builds by `BuiltInPlugins`. It scopes its view model with
`viewModel(key = "plugin-files-share")` so it does not share the Files screen's instance.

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
- **Host-owned surfaces.** The drawer and the screen host are rendered by the app from
  `PluginRegistry.plugins`. A plugin supplies data and composables; it never owns navigation.
- **Registry is a singleton `object`**, like `ProfileLock` and `NavigationController`. Tests call
  `PluginRegistry.clear()`.
- **No new dependencies, no manifest changes, no permissions.**

## Testing

```bash
./gradlew testDebugUnitTest --tests '*plugin*'   # plugin unit tests
./gradlew ktlintFormat && ./gradlew ktlintCheck  # style and ASCII import order
./gradlew checkColorLiterals                     # no hardcoded color literals
```

- `PluginRegistryTest`: validation, duplicates, reserved names, execution, cancellation.
- `SlashCommandDispatcherTest`: routing and precedence, including that every entry in
  `CLIENT_COMMANDS` is answered before plugin lookup.
- `ProfileLockTest`: plugin screens and commands are denied while locked.
- `SamplePluginTest` / `FileSharePluginTest`: the shape of a per-plugin test — register, assert
  `PluginRegistration.Accepted`, drive each command through `PluginRegistry.execute`.
- Exercise new screens on a device or emulator; a green unit suite does not prove a composable
  renders.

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
