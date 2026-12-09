package com.m57.hermescontrol.plugin

import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable

/** Navigation key for a plugin screen. One key type serves every plugin, so no per-plugin serializer is needed. */
@Serializable
data class PluginScreenKey(
    val pluginId: String,
    val screenId: String,
) : NavKey

/** A plugin screen with the plugin that owns it. */
class RegisteredScreen(
    val pluginId: String,
    val screen: PluginScreen,
) {
    val key = PluginScreenKey(pluginId, screen.id)
}

/** A plugin command with the plugin that owns it. */
class RegisteredCommand(
    val pluginId: String,
    val command: PluginSlashCommand,
)

/** A plugin chat action with the plugin that owns it. */
class RegisteredChatAction(
    val pluginId: String,
    val action: PluginChatAction,
)

/** An accepted plugin and the contributions read from it at registration. */
class RegisteredPlugin(
    val plugin: HermesPlugin,
    val screens: List<RegisteredScreen>,
    val commands: List<RegisteredCommand>,
    val chatActions: List<RegisteredChatAction> = emptyList(),
) {
    val manifest: PluginManifest get() = plugin.manifest
}

/** The outcome of [PluginRegistry.register]. A rejected plugin leaves the registry unchanged. */
sealed interface PluginRegistration {
    data class Accepted(
        val plugin: RegisteredPlugin,
    ) : PluginRegistration

    data class Rejected(
        val pluginId: String,
        val reason: String,
    ) : PluginRegistration
}

/**
 * Holds the registered plugins and answers lookups for navigation and slash dispatch.
 *
 * Registration is all-or-nothing: if any part of a plugin is invalid (bad id, duplicate id, a command
 * that shadows a built-in or another plugin's command, an API version newer than the app) the whole
 * plugin is rejected with a reason. The first registered plugin keeps a contested name.
 */
object PluginRegistry {
    val ID_PATTERN = Regex("[a-z][a-z0-9_]{0,31}(\\.[a-z][a-z0-9_]{0,31})*")
    val COMMAND_PATTERN = Regex("[a-z][a-z0-9_-]{0,31}")

    private val state = MutableStateFlow<List<RegisteredPlugin>>(emptyList())

    /** The registered plugins, in registration order. Collect it to react to changes. */
    val plugins: StateFlow<List<RegisteredPlugin>> = state.asStateFlow()

    fun register(plugin: HermesPlugin): PluginRegistration {
        val manifest = plugin.manifest
        val id = manifest.id

        fun reject(reason: String) = PluginRegistration.Rejected(id, reason)

        if (!ID_PATTERN.matches(id)) return reject("invalid plugin id")
        if (manifest.name.isBlank()) return reject("blank plugin name")
        if (manifest.apiVersion !in 1..PLUGIN_API_VERSION) {
            return reject("needs plugin API ${manifest.apiVersion}, app supports $PLUGIN_API_VERSION")
        }
        val screens: List<PluginScreen>
        val commands: List<PluginSlashCommand>
        val chatActions: List<PluginChatAction>
        try {
            screens = plugin.screens
            commands = plugin.slashCommands
            chatActions = plugin.chatActions
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return reject("failed to read contributions: ${e.message ?: e::class.java.simpleName}")
        }

        val screenIds = screens.map { it.id }
        if (screenIds.any { !ID_PATTERN.matches(it) }) return reject("invalid screen id")
        if (screenIds.size != screenIds.toSet().size) return reject("duplicate screen id")
        if (screens.any { it.label.isBlank() }) return reject("blank screen label")
        val names = commands.map { it.name }
        if (names.any { !COMMAND_PATTERN.matches(it) }) return reject("invalid command name")
        if (names.size != names.toSet().size) return reject("duplicate command name")
        names.firstOrNull { "/$it" in SLASH_COMMANDS_RESERVED }?.let { return reject("/$it is built in") }
        // Action labels are composable, so they are checked at render, not here. Ids are not: an
        // action id is the only stable handle a later API could use to replace or remove an action.
        val actionIds = chatActions.map { it.id }
        if (actionIds.any { !ID_PATTERN.matches(it) }) return reject("invalid chat action id")
        if (actionIds.size != actionIds.toSet().size) return reject("duplicate chat action id")

        var result: PluginRegistration = PluginRegistration.Rejected(id, "not registered")
        state.update { current ->
            if (current.any { it.manifest.id == id }) {
                result = reject("already registered")
                return@update current
            }
            val taken = current.flatMap { it.commands }.map { it.command.name }.toSet()
            names.firstOrNull { it in taken }?.let {
                result = reject("/$it belongs to another plugin")
                return@update current
            }
            val registered =
                RegisteredPlugin(
                    plugin = plugin,
                    screens = screens.map { RegisteredScreen(id, it) },
                    commands = commands.map { RegisteredCommand(id, it) },
                    chatActions = chatActions.map { RegisteredChatAction(id, it) },
                )
            result = PluginRegistration.Accepted(registered)
            current + registered
        }
        return result
    }

    /** Removes a plugin. Returns false when it was not registered. */
    fun unregister(pluginId: String): Boolean {
        var removed = false
        state.update { current ->
            removed = current.any { it.manifest.id == pluginId }
            current.filterNot { it.manifest.id == pluginId }
        }
        return removed
    }

    fun findScreen(key: PluginScreenKey): RegisteredScreen? =
        state.value
            .firstOrNull { it.manifest.id == key.pluginId }
            ?.screens
            ?.firstOrNull { it.screen.id == key.screenId }

    /** Whether [key] points at a screen that is registered now. */
    fun hasScreen(key: NavKey): Boolean = key is PluginScreenKey && findScreen(key) != null

    /** Looks up a command by its typed name, with or without the leading slash, ignoring case. */
    fun findCommand(typed: String): RegisteredCommand? {
        val name = typed.removePrefix("/").lowercase()
        return state.value.firstNotNullOfOrNull { p -> p.commands.firstOrNull { it.command.name == name } }
    }

    fun hasCommand(typed: String): Boolean = findCommand(typed) != null

    /** Every plugin command as `/name`, for the composer's suggestion list. */
    fun commandNames(): List<String> = commandNames(state.value)

    fun commandNames(plugins: List<RegisteredPlugin>): List<String> =
        plugins.flatMap { p -> p.commands.map { "/${it.command.name}" } }

    /**
     * Runs a plugin command. A thrown exception becomes [PluginCommandResult.Failed]; cancellation
     * propagates. An unknown name is also a failure, because the plugin may have been unregistered
     * between dispatch and execution.
     */
    suspend fun execute(
        typed: String,
        invocation: PluginCommandInvocation,
    ): PluginCommandResult {
        val registered = findCommand(typed) ?: return PluginCommandResult.Failed("Unknown plugin command: $typed")
        return try {
            registered.command.execute(invocation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PluginCommandResult.Failed("/${registered.command.name} failed: ${e.message ?: e::class.java.simpleName}")
        }
    }

    /** Test hook: forget every plugin. */
    internal fun clear() {
        state.value = emptyList()
    }
}
