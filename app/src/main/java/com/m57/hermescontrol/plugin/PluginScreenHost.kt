package com.m57.hermescontrol.plugin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import com.m57.hermescontrol.NavigationController
import com.m57.hermescontrol.R
import com.m57.hermescontrol.ui.common.EmptyState
import com.m57.hermescontrol.ui.common.HermesScaffold
import com.m57.hermescontrol.ui.common.NavIcon

/**
 * Renders the plugin screen behind [key]. When the plugin is gone (it was unregistered while the screen
 * was on the back stack, or a saved key outlived its plugin) it shows an empty state instead of crashing.
 */
@Composable
fun PluginScreenHost(
    key: PluginScreenKey,
    openDrawer: () -> Unit,
) {
    val plugins by PluginRegistry.plugins.collectAsState()
    val registered =
        plugins.firstOrNull { it.manifest.id == key.pluginId }?.screens?.firstOrNull {
            it.screen.id ==
                key.screenId
        }
    if (registered != null) {
        registered.screen.content(PluginScreenScope(openDrawer))
    } else {
        HermesScaffold(
            title = { androidx.compose.material3.Text(stringResource(R.string.plugin_screen_missing_title)) },
            navigationIcon = NavIcon.Back { NavigationController.goBack() },
            drawerGesturesEnabled = false,
        ) {
            EmptyState(
                title = stringResource(R.string.plugin_screen_missing_title),
                subtitle = stringResource(R.string.plugin_screen_missing_subtitle),
            )
        }
    }
}
