package com.m57.hermescontrol.plugin.deck

import com.m57.hermescontrol.plugin.BuiltInPlugins
import com.m57.hermescontrol.plugin.PluginRegistration
import com.m57.hermescontrol.plugin.PluginRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

class DeckPluginTest {
    @Test
    fun `deck registers with one valid screen and ships in release builds`() {
        PluginRegistry.clear()
        try {
            val outcome = PluginRegistry.register(DeckPlugin)
            assertTrue(outcome is PluginRegistration.Accepted)
            assertTrue(BuiltInPlugins.all().any { it.manifest.id == "deck" })
        } finally {
            PluginRegistry.clear()
        }
    }
}
