package com.m57.hermescontrol.plugin

import com.m57.hermescontrol.BuildConfig
import com.m57.hermescontrol.plugin.sample.SamplePlugin

/** The plugins that ship inside the app. Debug builds include the sample plugin; release builds ship none. */
object BuiltInPlugins {
    fun all(): List<HermesPlugin> = if (BuildConfig.DEBUG) listOf(SamplePlugin) else emptyList()

    /** Registers [all] and logs each rejection. A rejected plugin never blocks startup. */
    fun registerAll(log: (String) -> Unit = {}) {
        all().forEach { plugin ->
            val outcome = PluginRegistry.register(plugin)
            if (outcome is PluginRegistration.Rejected) log("Plugin ${outcome.pluginId} rejected: ${outcome.reason}")
        }
    }
}
