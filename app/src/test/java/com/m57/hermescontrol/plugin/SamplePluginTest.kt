package com.m57.hermescontrol.plugin

import com.m57.hermescontrol.plugin.sample.SamplePlugin
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SamplePluginTest {
    @Before
    fun setUp() = PluginRegistry.clear()

    @After
    fun tearDown() = PluginRegistry.clear()

    @Test
    fun `the sample plugin passes registration`() {
        assertTrue(PluginRegistry.register(SamplePlugin) is PluginRegistration.Accepted)
        assertTrue(PluginRegistry.hasScreen(PluginScreenKey("sample", "hello")))
    }

    @Test
    fun `echo repeats its arguments and demands some`() =
        runTest {
            PluginRegistry.register(SamplePlugin)

            assertEquals(
                PluginCommandResult.Reply("hello there"),
                PluginRegistry.execute("/echo", PluginCommandInvocation("hello there")),
            )
            assertEquals(
                PluginCommandResult.Failed("usage: /echo <text>"),
                PluginRegistry.execute("/echo", PluginCommandInvocation("")),
            )
        }
}
