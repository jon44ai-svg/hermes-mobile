package com.m57.hermescontrol.plugin.files

import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.m57.hermescontrol.R
import com.m57.hermescontrol.data.local.AuthManager
import com.m57.hermescontrol.data.model.ManagedFileEntry
import com.m57.hermescontrol.data.remote.GatewayFileResult
import com.m57.hermescontrol.launchExternalActivityWithLease
import com.m57.hermescontrol.plugin.PluginScreenScope
import com.m57.hermescontrol.ui.chat.MediaExportHelper
import com.m57.hermescontrol.ui.chat.MediaSaveStrategy
import com.m57.hermescontrol.ui.chat.components.CompactSearchInput
import com.m57.hermescontrol.ui.chat.mediaSaveStrategy
import com.m57.hermescontrol.ui.common.EmptyState
import com.m57.hermescontrol.ui.common.ErrorState
import com.m57.hermescontrol.ui.common.HermesScaffold
import com.m57.hermescontrol.ui.common.HermesTooltip
import com.m57.hermescontrol.ui.common.NavIcon
import com.m57.hermescontrol.ui.common.SkeletonListState
import com.m57.hermescontrol.ui.files.FilesViewModel
import com.m57.hermescontrol.ui.files.fileIcon
import com.m57.hermescontrol.ui.files.fileSubtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import com.m57.hermescontrol.ui.common.ExpressiveCircularProgressIndicator as CircularProgressIndicator
import com.m57.hermescontrol.ui.common.ExpressiveIconButton as IconButton

private val contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
private val itemSpacing = Arrangement.spacedBy(8.dp)

/** Where [com.m57.hermescontrol.data.remote.GatewayFileClient.fetch] streams the bytes before export. */
private fun cachedFilesDir(context: Context): File = File(context.cacheDir, "shared_files")

/**
 * Reports whether [text] fuzzy-matches [query]: true when the lowercased query is a substring of
 * [text], or when every query character appears in [text] in order (subsequence). A blank query
 * matches everything. Matching is case-insensitive.
 */
internal fun fuzzyMatch(
    query: String,
    text: String,
): Boolean {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return true
    val t = text.lowercase()
    if (t.contains(q)) return true
    var qi = 0
    for (c in t) {
        if (c == q[qi]) {
            qi += 1
            if (qi == q.length) return true
        }
    }
    return false
}

/** Filters a listing by [query] against both file name and full path, keeping the given order. */
internal fun List<ManagedFileEntry>.filterByFuzzyQuery(query: String): List<ManagedFileEntry> =
    if (query.isBlank()) {
        this
    } else {
        filter { entry -> fuzzyMatch(query, entry.name) || fuzzyMatch(query, entry.path) }
    }

@Composable
internal fun FileShareScreen(scope: PluginScreenScope) {
    val context = LocalContext.current
    // Explicit key: NavDisplay declares no entryDecorators in this app, so `viewModel {}` resolves to
    // the activity-level store. Without a distinct key this screen would share the built-in Files
    // screen's instance, and its clearScopeOwnedState() would cancel an upload in progress there.
    val viewModel: FilesViewModel = viewModel(key = "plugin-files-share") { FilesViewModel() }
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val dataScope by AuthManager.dataScopeFlow.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()
    var pendingSave by remember { mutableStateOf<Pair<String, String>?>(null) }
    var searchQuery by remember { mutableStateOf("") }

    val saveSuccess = stringResource(R.string.plugin_files_saved)
    val saveFailed = stringResource(R.string.plugin_files_save_failed)
    val shareFailed = stringResource(R.string.plugin_files_share_failed)
    val shareTitle = stringResource(R.string.plugin_files_share_title)

    // API 26-28 only: MediaStore.Downloads needs a user-picked destination (#1328 pattern).
    val saveDocumentLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { target ->
            val pending = pendingSave
            pendingSave = null
            if (target == null || pending == null) return@rememberLauncherForActivityResult
            coroutineScope.launch {
                try {
                    MediaExportHelper.saveMediaToUri(
                        context = context,
                        sourceUri = pending.first,
                        targetUri = target,
                        fallbackMime = "application/octet-stream",
                    )
                    toast(context, saveSuccess)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    toast(context, saveFailed)
                }
            }
        }

    fun onSave(entry: ManagedFileEntry) {
        viewModel.downloadToCache(entry, cachedFilesDir(context)) { result ->
            val file = (result as? GatewayFileResult.Success)?.file
            if (file == null) {
                toast(context, failureMessage(context, result))
                return@downloadToCache
            }
            val viaMediaStore =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    mediaSaveStrategy() == MediaSaveStrategy.MEDIA_STORE
            if (!viaMediaStore) {
                pendingSave = file.cacheFile.absolutePath to file.name
                saveDocumentLauncher.launch(
                    MediaExportHelper.resolveDisplayName(file.name, file.mimeType, file.cacheFile.absolutePath),
                )
                return@downloadToCache
            }
            coroutineScope.launch {
                try {
                    // The SDK compare is repeated here on purpose: lint's NewApi check only proves the
                    // @RequiresApi(Q) call is safe when the guard dominates it directly, not through
                    // a boolean hoisted in an enclosing scope.
                    val message =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            MediaExportHelper.saveMediaToDownloads(
                                context = context,
                                uri = file.cacheFile.absolutePath,
                                fallbackMime = file.mimeType,
                                displayName = file.name,
                            )
                        } else {
                            saveFailed
                        }
                    toast(context, message)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    toast(context, saveFailed)
                }
            }
        }
    }

    fun onShare(entry: ManagedFileEntry) {
        viewModel.downloadToCache(entry, cachedFilesDir(context)) { result ->
            val file = (result as? GatewayFileResult.Success)?.file
            if (file == null) {
                toast(context, failureMessage(context, result))
                return@downloadToCache
            }
            coroutineScope.launch {
                try {
                    val send =
                        MediaExportHelper.shareMedia(
                            context = context,
                            uri = file.cacheFile.absolutePath,
                            fallbackMime = file.mimeType,
                            displayName = file.name,
                        )
                    if (send == null) {
                        toast(context, shareFailed)
                        return@launch
                    }
                    val chooser = Intent.createChooser(send, shareTitle)
                    launchExternalActivityWithLease(context) { context.startActivity(chooser) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    toast(context, shareFailed)
                }
            }
        }
    }

    // A new server/profile context must not keep the old directory (PR #1192).
    LaunchedEffect(dataScope) {
        viewModel.clearScopeOwnedState()
        viewModel.load()
    }

    HermesScaffold(
        title = { Text(stringResource(R.string.plugin_files_screen_title)) },
        navigationIcon = NavIcon.Menu(scope.openDrawer),
        isRefreshing = state.isLoading,
        onRefresh = {
            // A pull-to-refresh also clears the filter so the whole directory reloads honestly.
            searchQuery = ""
            viewModel.refresh()
        },
    ) { _ ->
        val visibleEntries = state.entries.filterByFuzzyQuery(searchQuery)
        val searchActive = searchQuery.isNotBlank()
        val noMatches = searchActive && visibleEntries.isEmpty() && state.entries.isNotEmpty()
        Column(modifier = Modifier.fillMaxSize()) {
            CompactSearchInput(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 4.dp),
                isError = noMatches,
                placeholder = stringResource(R.string.plugin_files_search_hint),
            )
            when {
                state.isLoading && state.entries.isEmpty() -> {
                    SkeletonListState()
                }

                state.errorMessage != null && state.entries.isEmpty() -> {
                    ErrorState(message = state.errorMessage ?: "", onRetry = viewModel::refresh)
                }

                noMatches -> {
                    EmptyState(
                        title = stringResource(R.string.plugin_files_search_empty_title),
                        subtitle = stringResource(R.string.plugin_files_search_empty_desc),
                        onAction = { searchQuery = "" },
                        actionLabel = stringResource(R.string.plugin_files_search_clear),
                    )
                }

                state.entries.isEmpty() -> {
                    EmptyState(
                        title = stringResource(R.string.plugin_files_empty_title),
                        subtitle = stringResource(R.string.plugin_files_empty_desc),
                        onAction = viewModel::refresh,
                        actionLabel = stringResource(R.string.content_desc_refresh),
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = contentPadding,
                        verticalArrangement = itemSpacing,
                    ) {
                        if (state.parentPath != null && !searchActive) {
                            item(key = "up") {
                                FileShareRow(
                                    icon = Icons.Filled.ArrowUpward,
                                    name = "..",
                                    subtitle = stringResource(R.string.files_action_up),
                                    isBusy = false,
                                    onOpen = viewModel::navigateUp,
                                )
                            }
                        }
                        items(items = visibleEntries, key = { it.path }) { entry ->
                            FileShareRow(
                                icon = fileIcon(entry),
                                name = entry.name,
                                subtitle = fileSubtitle(entry),
                                isBusy = state.openingPath == entry.path,
                                onOpen = { if (entry.isDirectory) viewModel.navigateTo(entry) },
                                onSave = { onSave(entry) },
                                onShare = { onShare(entry) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FileShareRow(
    icon: ImageVector,
    name: String,
    subtitle: String?,
    isBusy: Boolean,
    onOpen: (() -> Unit)? = null,
    onSave: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(enabled = !isBusy && onOpen != null) { onOpen?.invoke() },
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (isBusy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                if (onSave != null) {
                    HermesTooltip(stringResource(R.string.plugin_files_action_save)) {
                        IconButton(onClick = onSave) {
                            Icon(
                                imageVector = Icons.Filled.Download,
                                contentDescription = stringResource(R.string.plugin_files_action_save),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
                if (onShare != null) {
                    HermesTooltip(stringResource(R.string.plugin_files_action_share)) {
                        IconButton(onClick = onShare) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = stringResource(R.string.plugin_files_action_share),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Maps a download failure onto the message shown in the toast. */
private fun failureMessage(
    context: Context,
    result: GatewayFileResult,
): String =
    context.getString(
        when (result) {
            GatewayFileResult.NotFound -> R.string.plugin_files_error_not_found
            GatewayFileResult.Forbidden -> R.string.plugin_files_error_forbidden
            GatewayFileResult.TooLarge -> R.string.plugin_files_error_too_large
            GatewayFileResult.Unauthorized -> R.string.plugin_files_error_unauthorized
            is GatewayFileResult.Failure -> R.string.plugin_files_error_failed
            is GatewayFileResult.Success -> R.string.plugin_files_save_failed
        },
    )

private fun toast(
    context: Context,
    message: String,
) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
