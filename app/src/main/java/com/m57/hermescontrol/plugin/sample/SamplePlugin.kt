package com.m57.hermescontrol.plugin.sample

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Science
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginCommandResult
import com.m57.hermescontrol.plugin.PluginManifest
import com.m57.hermescontrol.plugin.PluginScreen
import com.m57.hermescontrol.plugin.PluginSlashCommand
import com.m57.hermescontrol.ui.common.HermesScaffold
import com.m57.hermescontrol.ui.common.NavIcon

/**
 * Reference plugin, registered in debug builds only. It shows the three moving parts: a manifest, one
 * drawer screen and one slash command (`/echo <text>`). Copy it as a starting point.
 */
object SamplePlugin : HermesPlugin {
    override val manifest =
        PluginManifest(
            id = "sample",
            name = "Sample plugin",
            version = "1.0.0",
            description = "Demonstrates the plugin API.",
        )

    override val screens =
        listOf(
            PluginScreen(id = "hello", label = "Sample", icon = Icons.Filled.Science) { scope ->
                HermesScaffold(
                    title = { Text("Sample plugin") },
                    navigationIcon = NavIcon.Menu(scope.openDrawer),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Hello from a plugin.", style = MaterialTheme.typography.titleMedium)
                        Text("Try /echo hi in the chat.", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            },
        )

    override val slashCommands =
        listOf(
            PluginSlashCommand(name = "echo", description = "Repeat the text back") { invocation ->
                if (invocation.args.isEmpty()) {
                    PluginCommandResult.Failed("usage: /echo <text>")
                } else {
                    PluginCommandResult.Reply(invocation.args)
                }
            },
        )
}
