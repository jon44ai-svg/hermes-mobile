package com.m57.hermescontrol.plugin.deck

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginManifest
import com.m57.hermescontrol.plugin.PluginScreen

/** One drawer screen for everything that needs the user: decisions, live sessions, unread results. */
object DeckPlugin : HermesPlugin {
    override val manifest =
        PluginManifest(
            id = "deck",
            name = "Deck",
            version = "1.0.0",
            description = "Answer approvals and follow live sessions and agents in one place.",
        )

    override val screens =
        listOf(
            PluginScreen(id = "deck", label = "Deck", icon = Icons.Filled.Notifications) { scope ->
                DeckScreen(scope)
            },
        )
}
