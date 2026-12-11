package com.m57.hermescontrol.ui.chat.edit

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginChatAction
import com.m57.hermescontrol.plugin.PluginChatMessage
import com.m57.hermescontrol.plugin.PluginManifest
import com.m57.hermescontrol.plugin.PluginRegistration
import com.m57.hermescontrol.plugin.PluginRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat-action contribution: what the registry accepts, and what it refuses whole. */
class PluginChatActionTest {
    @After
    fun tearDown() {
        PluginRegistry.clear()
    }

    private fun plugin(
        id: String = "edit_message",
        actions: List<PluginChatAction>,
    ) = object : HermesPlugin {
        override val manifest = PluginManifest(id = id, name = "Edit", version = "1.0.0")
        override val chatActions = actions
    }

    private fun action(
        id: String = "edit",
        applies: (PluginChatMessage) -> Boolean = { true },
    ) = PluginChatAction(
        id = id,
        icon = Icons.Filled.Edit,
        label = { "Edit" },
        appliesTo = applies,
        content = { _ -> },
    )

    @Test
    fun `accepts a plugin that contributes a chat action`() {
        val outcome = PluginRegistry.register(plugin(actions = listOf(action())))

        assertTrue(outcome is PluginRegistration.Accepted)
        assertEquals(1, (outcome as PluginRegistration.Accepted).plugin.chatActions.size)
    }

    @Test
    fun `rejects a chat action id that is not a valid id`() {
        val outcome = PluginRegistry.register(plugin(actions = listOf(action(id = "Edit Now"))))

        assertEquals("invalid chat action id", (outcome as PluginRegistration.Rejected).reason)
    }

    @Test
    fun `rejects duplicate chat action ids within one plugin`() {
        val outcome = PluginRegistry.register(plugin(actions = listOf(action(), action())))

        assertEquals("duplicate chat action id", (outcome as PluginRegistration.Rejected).reason)
    }

    @Test
    fun `a plugin that throws while reading actions is rejected whole`() {
        val broken =
            object : HermesPlugin {
                override val manifest = PluginManifest(id = "broken_plugin", name = "Broken", version = "1")
                override val chatActions: List<PluginChatAction>
                    get() = error("boom")
            }

        val outcome = PluginRegistry.register(broken)

        assertTrue(outcome is PluginRegistration.Rejected)
        assertTrue((outcome as PluginRegistration.Rejected).reason.startsWith("failed to read contributions"))
        assertTrue(PluginRegistry.plugins.value.isEmpty())
    }
}
