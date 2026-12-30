package com.m57.hermescontrol.plugin

import com.m57.hermescontrol.BuildConfig
import com.m57.hermescontrol.plugin.deck.DeckPlugin
import com.m57.hermescontrol.plugin.edit.EditMessagePlugin
import com.m57.hermescontrol.plugin.files.FileSharePlugin
import com.m57.hermescontrol.plugin.sample.SamplePlugin

/** The plugins that ship inside the app. Debug builds also include the sample plugin. */
object BuiltInPlugins {
    fun all(): List<HermesPlugin> =
        buildList {
            add(FileSharePlugin)
            add(EditMessagePlugin)
            add(DeckPlugin)
            if (BuildConfig.DEBUG) add(SamplePlugin)
        }

    /** Registers [all] and logs each rejection. A rejected plugin never blocks startup. */
    fun registerAll(log: (String) -> Unit = {}) {
        all().forEach { plugin ->
            val outcome = PluginRegistry.register(plugin)
            if (outcome is PluginRegistration.Rejected) log("Plugin ${outcome.pluginId} rejected: ${outcome.reason}")
        }
    }
}
