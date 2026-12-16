package com.m57.hermescontrol.plugin.files

import com.m57.hermescontrol.plugin.PluginRegistration
import com.m57.hermescontrol.plugin.PluginRegistry
import com.m57.hermescontrol.plugin.PluginScreenKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FileSharePluginTest {
    @Before
    fun setUp() = PluginRegistry.clear()

    @After
    fun tearDown() = PluginRegistry.clear()

    @Test
    fun `the files plugin registers one share screen`() {
        assertTrue(PluginRegistry.register(FileSharePlugin) is PluginRegistration.Accepted)
        val registered = PluginRegistry.findScreen(PluginScreenKey("files", "share"))
        assertEquals("Files share", registered?.screen?.label)
    }
}
