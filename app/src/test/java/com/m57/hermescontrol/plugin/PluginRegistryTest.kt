package com.m57.hermescontrol.plugin

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Science
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PluginRegistryTest {
    @Before
    fun setUp() = PluginRegistry.clear()

    @After
    fun tearDown() = PluginRegistry.clear()

    private fun plugin(
        id: String = "demo",
        apiVersion: Int = PLUGIN_API_VERSION,
        screens: List<PluginScreen> = emptyList(),
        commands: List<PluginSlashCommand> = emptyList(),
    ): HermesPlugin =
        object : HermesPlugin {
            override val manifest = PluginManifest(id = id, name = "Demo", version = "1", apiVersion = apiVersion)
            override val screens = screens
            override val slashCommands = commands
        }

    private fun screen(id: String = "home") = PluginScreen(id, "Home", Icons.Filled.Science) { }

    private fun command(
        name: String,
        run: suspend (PluginCommandInvocation) -> PluginCommandResult = { PluginCommandResult.Handled },
    ) = PluginSlashCommand(name, "d", run)

    private fun assertRejected(
        plugin: HermesPlugin,
        reasonContains: String,
    ) {
        val outcome = PluginRegistry.register(plugin)
        assertTrue("expected rejection, got $outcome", outcome is PluginRegistration.Rejected)
        assertTrue((outcome as PluginRegistration.Rejected).reason.contains(reasonContains))
    }

    @Test
    fun `accepted plugin exposes its screens and commands`() {
        val outcome = PluginRegistry.register(plugin(screens = listOf(screen()), commands = listOf(command("ping"))))

        assertTrue(outcome is PluginRegistration.Accepted)
        assertEquals(1, PluginRegistry.plugins.value.size)
        assertNotNull(PluginRegistry.findScreen(PluginScreenKey("demo", "home")))
        assertTrue(PluginRegistry.hasScreen(PluginScreenKey("demo", "home")))
        assertNull(PluginRegistry.findScreen(PluginScreenKey("demo", "other")))
        assertNull(PluginRegistry.findScreen(PluginScreenKey("nope", "home")))
        assertEquals(listOf("/ping"), PluginRegistry.commandNames())
    }

    @Test
    fun `command lookup ignores case and the leading slash`() {
        PluginRegistry.register(plugin(commands = listOf(command("ping"))))

        assertTrue(PluginRegistry.hasCommand("/ping"))
        assertTrue(PluginRegistry.hasCommand("/PING"))
        assertTrue(PluginRegistry.hasCommand("ping"))
        assertFalse(PluginRegistry.hasCommand("/pong"))
    }

    @Test
    fun `invalid ids are rejected`() {
        listOf("", "Demo", "1demo", "de mo", "demo.", "a".repeat(40)).forEach {
            assertRejected(plugin(id = it), "invalid plugin id")
        }
        assertRejected(plugin(screens = listOf(screen("Bad Id"))), "invalid screen id")
        assertRejected(plugin(commands = listOf(command("/slash"))), "invalid command name")
        assertRejected(plugin(commands = listOf(command("Upper"))), "invalid command name")
        assertTrue(PluginRegistry.plugins.value.isEmpty())
    }

    @Test
    fun `dotted ids are accepted`() {
        assertTrue(PluginRegistry.register(plugin(id = "com.example.demo")) is PluginRegistration.Accepted)
    }

    @Test
    fun `duplicate plugin id screen id and command name are rejected`() {
        PluginRegistry.register(plugin(commands = listOf(command("ping"))))

        assertRejected(plugin(), "already registered")
        assertRejected(plugin(id = "other", commands = listOf(command("ping"))), "belongs to another plugin")
        assertRejected(plugin(id = "x", screens = listOf(screen("a"), screen("a"))), "duplicate screen id")
        assertRejected(plugin(id = "y", commands = listOf(command("a"), command("a"))), "duplicate command name")
        assertEquals(1, PluginRegistry.plugins.value.size)
    }

    @Test
    fun `built in and blocked commands cannot be claimed`() {
        listOf("new", "model", "stop", "queue", "history", "clear", "config").forEach {
            assertRejected(plugin(commands = listOf(command(it))), "built in")
        }
    }

    @Test
    fun `a newer api version is rejected`() {
        assertRejected(plugin(apiVersion = PLUGIN_API_VERSION + 1), "plugin API")
        assertRejected(plugin(apiVersion = 0), "plugin API")
    }

    @Test
    fun `blank labels are rejected and a rejected plugin leaves nothing behind`() {
        val blank = PluginScreen("home", " ", Icons.Filled.Science) { }
        assertRejected(plugin(screens = listOf(blank), commands = listOf(command("ping"))), "blank screen label")
        assertFalse(PluginRegistry.hasCommand("ping"))
    }

    @Test
    fun `a plugin that throws while contributing is rejected not propagated`() {
        val broken =
            object : HermesPlugin {
                override val manifest = PluginManifest("broken", "Broken", "1")
                override val screens: List<PluginScreen> get() = error("boom")
            }
        assertRejected(broken, "boom")
    }

    @Test
    fun `unregister removes the plugin and its contributions`() {
        PluginRegistry.register(plugin(screens = listOf(screen()), commands = listOf(command("ping"))))

        assertTrue(PluginRegistry.unregister("demo"))
        assertFalse(PluginRegistry.unregister("demo"))
        assertFalse(PluginRegistry.hasCommand("ping"))
        assertFalse(PluginRegistry.hasScreen(PluginScreenKey("demo", "home")))
        assertTrue(PluginRegistry.register(plugin(commands = listOf(command("ping")))) is PluginRegistration.Accepted)
    }

    @Test
    fun `execute returns the plugin result with the typed arguments`() =
        runTest {
            PluginRegistry.register(
                plugin(commands = listOf(command("echo") { PluginCommandResult.Reply("got ${it.args}") })),
            )

            val result = PluginRegistry.execute("/echo", PluginCommandInvocation("hi"))

            assertEquals(PluginCommandResult.Reply("got hi"), result)
        }

    @Test
    fun `execute turns an exception into Failed`() =
        runTest {
            PluginRegistry.register(plugin(commands = listOf(command("bad") { error("kaput") })))

            val result = PluginRegistry.execute("/bad", PluginCommandInvocation(""))

            assertEquals(PluginCommandResult.Failed("/bad failed: kaput"), result)
        }

    @Test
    fun `execute lets cancellation through`() =
        runTest {
            PluginRegistry.register(plugin(commands = listOf(command("slow") { throw CancellationException("stop") })))

            val thrown = runCatching { PluginRegistry.execute("/slow", PluginCommandInvocation("")) }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
        }

    @Test
    fun `execute of an unknown command is a failure`() =
        runTest {
            val result = PluginRegistry.execute("/ghost", PluginCommandInvocation(""))

            assertTrue(result is PluginCommandResult.Failed)
        }
}
