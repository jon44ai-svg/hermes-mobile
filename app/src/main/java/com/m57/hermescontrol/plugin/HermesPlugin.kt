package com.m57.hermescontrol.plugin

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector

/** Version of the in-app plugin API. Bump on a breaking change to anything in this package. */
const val PLUGIN_API_VERSION = 1

/** Identifies a plugin. [id] must match [PluginRegistry.ID_PATTERN]; it namespaces every contribution. */
data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    /** The [PLUGIN_API_VERSION] the plugin was written against. Newer than the app supports is rejected. */
    val apiVersion: Int = PLUGIN_API_VERSION,
)

/**
 * An in-app extension of Hermes Mobile.
 *
 * A plugin contributes screens (drawer entries) and slash commands. It is compiled into the app and
 * trusted like the rest of the code base. It is NOT sandboxed. The registry catches exceptions from
 * [PluginSlashCommand.execute] and from the contribution getters, but it cannot isolate
 * composables: a plugin screen that throws during composition crashes the app, as any screen would.
 *
 * Register an instance with [PluginRegistry.register]. Contribution getters are read once, at
 * registration, so they must be cheap and side-effect free.
 */
interface HermesPlugin {
    val manifest: PluginManifest

    /** Screens shown in the drawer's "Plugins" section. */
    val screens: List<PluginScreen> get() = emptyList()

    /** Slash commands handled on the device, without a gateway round trip. */
    val slashCommands: List<PluginSlashCommand> get() = emptyList()

    /** Per-user-message actions, shown in the bubble's action row and opened in a sheet. */
    val chatActions: List<PluginChatAction> get() = emptyList()
}

/** What a plugin screen's content receives. */
class PluginScreenScope(
    val openDrawer: () -> Unit,
)

/**
 * A drawer destination. [id] must match [PluginRegistry.ID_PATTERN] and be unique within the plugin.
 * [label] is shown verbatim, so plugins localize it themselves. The content should build on
 * `HermesScaffold` like the built-in screens, and implement loading, error and empty states.
 */
class PluginScreen(
    val id: String,
    val label: String,
    val icon: ImageVector,
    val content: @Composable (PluginScreenScope) -> Unit,
)

/** The arguments typed after the command, trimmed. Empty when none were given. */
class PluginCommandInvocation(
    val args: String,
)

/** What a plugin command did. */
sealed interface PluginCommandResult {
    /** Show [text] in the transcript as local feedback. Nothing is sent to the agent. */
    data class Reply(
        val text: String,
    ) : PluginCommandResult

    /** The command did its work and has nothing to say. */
    data object Handled : PluginCommandResult

    /** The command could not finish. [message] is shown in the transcript. */
    data class Failed(
        val message: String,
    ) : PluginCommandResult
}

/**
 * A client-side slash command. [name] is written without the leading slash, lowercase, and must match
 * [PluginRegistry.COMMAND_PATTERN]. Names the app handles itself ([SLASH_COMMANDS_RESERVED]) are refused.
 */
class PluginSlashCommand(
    val name: String,
    val description: String,
    val execute: suspend (PluginCommandInvocation) -> PluginCommandResult,
)
