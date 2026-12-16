package com.m57.hermescontrol.plugin.files

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import com.m57.hermescontrol.plugin.HermesPlugin
import com.m57.hermescontrol.plugin.PluginManifest
import com.m57.hermescontrol.plugin.PluginScreen

/**
 * Saves and shares files from the gateway's managed files directory.
 *
 * The screen reuses the built-in Files listing ([com.m57.hermescontrol.ui.files.FilesViewModel]) and
 * streams each file through [com.m57.hermescontrol.data.remote.GatewayFileClient] into the app cache
 * before handing it to MediaStore/SAF/ACTION_SEND, so nothing is buffered in the heap.
 */
object FileSharePlugin : HermesPlugin {
    override val manifest =
        PluginManifest(
            id = "files",
            name = "Files download & share",
            version = "1.0.0",
            description = "Save or share any file in the managed files directory.",
        )

    override val screens =
        listOf(
            PluginScreen(id = "share", label = "Files share", icon = Icons.Filled.Share) { scope ->
                FileShareScreen(scope)
            },
        )
}
