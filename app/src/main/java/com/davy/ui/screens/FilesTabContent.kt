package com.davy.ui.screens

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.davy.R
import com.davy.data.local.entity.FileEntryEntity
import com.davy.data.repository.FileRepository
import com.davy.files.DocumentIds
import com.davy.files.FileCacheSettings
import com.davy.ui.viewmodels.FilesViewModel

/** Files tab of an account (R19): folder browser with pins, cache usage and cache settings. */
@Composable
fun FilesTabContent(
    accountId: Long,
    listState: LazyListState,
    viewModel: FilesViewModel = hiltViewModel(key = "files-$accountId"),
) {
    LaunchedEffect(accountId) { viewModel.load(accountId) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val pins by viewModel.pins.collectAsStateWithLifecycle()
    val cacheSize by viewModel.cacheSize.collectAsStateWithLifecycle()
    val pinnedSize by viewModel.pinnedSize.collectAsStateWithLifecycle()
    val limitMb by viewModel.cacheLimitMb.collectAsStateWithLifecycle()
    val wifiOnly by viewModel.pinsWifiOnly.collectAsStateWithLifecycle()
    val nextcloud by viewModel.isNextcloud.collectAsStateWithLifecycle()
    val context = LocalContext.current

    BackHandler(enabled = state.path.isNotEmpty()) { viewModel.up() }
    LaunchedEffect(state.message) {
        state.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.messageShown()
        }
    }

    // Bottom padding keeps the last rows clear of the floating sync buttons.
    LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 120.dp)) {
        item {
            StorageCard(
                cacheSize = cacheSize,
                pinnedSize = pinnedSize,
                limitMb = limitMb,
                wifiOnly = wifiOnly,
                onLimit = viewModel::setCacheLimit,
                onClearCache = viewModel::clearCache,
                onWifiOnly = viewModel::setPinsWifiOnly,
            )
        }
        item { Breadcrumb(state.path, onOpen = viewModel::open, onRefresh = viewModel::refresh) }
        if (state.loading || state.sharing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        state.error?.let { error ->
            item {
                Text(
                    stringResource(R.string.files_load_failed, error),
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
        if (!state.loading && state.error == null && state.children.isEmpty()) {
            item { Text(stringResource(R.string.files_empty_folder), modifier = Modifier.padding(16.dp)) }
        }
        items(state.children, key = { it.path }) { entry ->
            val direct = pins.any { it.path == entry.path }
            val byFolder = !direct && pins.any { entry.path.startsWith(it.path + "/") }
            FileRow(
                entry = entry,
                pinnedDirectly = direct,
                pinnedByFolder = byFolder,
                onClick = { if (entry.isDir) viewModel.open(entry.path) else openFile(context, accountId, entry) },
                onTogglePin = { viewModel.togglePin(entry, direct) },
                onShare = if (nextcloud) ({ viewModel.share(entry) }) else null,
            )
        }
    }

    state.pinPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = viewModel::dismissPin,
            title = { Text(stringResource(R.string.files_pin_folder_title)) },
            text = {
                val size = prompt.size
                when {
                    size == null -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.files_calculating_size))
                    }
                    size < 0 -> Text(stringResource(R.string.files_pin_folder_size_unknown))
                    else -> Text(stringResource(R.string.files_pin_folder_text, prompt.entry.name, Formatter.formatShortFileSize(context, size)))
                }
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmPin, enabled = prompt.size != null) { Text(stringResource(R.string.files_pin)) }
            },
            dismissButton = { TextButton(onClick = viewModel::dismissPin) { Text(stringResource(R.string.cancel)) } },
        )
    }

    state.sharePrompt?.let { entry ->
        ShareDialog(entry.name, onCreate = viewModel::createShare, onDismiss = viewModel::dismissShare)
    }
}

@Composable
private fun ShareDialog(name: String, onCreate: (password: String, expireDays: Int?) -> Unit, onDismiss: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var days by remember { mutableStateOf<Int?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.files_share_title)) },
        text = {
            Column {
                Text(stringResource(R.string.files_share_text, name))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.files_share_password)) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                Text(stringResource(R.string.files_share_expiry), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(null, 7, 30).forEach { option ->
                        FilterChip(
                            selected = days == option,
                            onClick = { days = option },
                            label = { Text(if (option == null) stringResource(R.string.files_share_no_expiry) else stringResource(R.string.files_share_days, option)) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(password, days) }) { Text(stringResource(R.string.files_share_create)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun StorageCard(
    cacheSize: Long,
    pinnedSize: Long,
    limitMb: Int,
    wifiOnly: Boolean,
    onLimit: (Int) -> Unit,
    onClearCache: () -> Unit,
    onWifiOnly: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.files_cache_usage, size(cacheSize), size(limitMb * MB)), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.files_offline_usage, size(pinnedSize)), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) {
                        Text("${stringResource(R.string.files_cache_limit)}: ${size(limitMb * MB)}")
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        FileCacheSettings.OPTIONS_MB.forEach { option ->
                            DropdownMenuItem(text = { Text(size(option * MB)) }, onClick = {
                                expanded = false
                                onLimit(option)
                            })
                        }
                    }
                }
                TextButton(onClick = onClearCache, enabled = cacheSize > 0) { Text(stringResource(R.string.files_clear_cache)) }
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.files_pins_wifi_only), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(checked = wifiOnly, onCheckedChange = onWifiOnly)
            }
        }
    }
}

@Composable
private fun Breadcrumb(path: String, onOpen: (String) -> Unit, onRefresh: () -> Unit) {
    val segments = if (path.isEmpty()) emptyList() else path.split('/')
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(start = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
        ) {
            TextButton(onClick = { onOpen("") }) { Text(stringResource(R.string.files_tab)) }
            segments.forEachIndexed { index, name ->
                Icon(Icons.Default.ChevronRight, contentDescription = null, modifier = Modifier.size(16.dp))
                TextButton(onClick = { onOpen(segments.take(index + 1).joinToString("/")) }) {
                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        IconButton(onClick = onRefresh) {
            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.content_description_sync))
        }
    }
}

@Composable
private fun FileRow(
    entry: FileEntryEntity,
    pinnedDirectly: Boolean,
    pinnedByFolder: Boolean,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onShare: (() -> Unit)?,
) {
    val context = LocalContext.current
    val details = when {
        pinnedByFolder -> stringResource(R.string.files_pinned_by_folder)
        entry.isDir -> null
        else -> Formatter.formatShortFileSize(context, entry.size)
    }
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = {
            Icon(if (entry.isDir) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile, contentDescription = null)
        },
        headlineContent = { Text(entry.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = details?.let { { Text(it) } },
        trailingContent = {
            Row {
                onShare?.let { share ->
                    IconButton(onClick = share) {
                        Icon(Icons.Default.Link, contentDescription = stringResource(R.string.files_share_link), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                val pinned = pinnedDirectly || pinnedByFolder
                IconButton(onClick = onTogglePin, enabled = !pinnedByFolder) {
                    Icon(
                        if (pinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                        contentDescription = stringResource(if (pinnedDirectly) R.string.files_unpin else R.string.files_pin),
                        tint = if (pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

private const val MB = 1_000_000L

private fun openFile(context: Context, accountId: Long, entry: FileEntryEntity) {
    val uri = DocumentsContract.buildDocumentUri(DocumentIds.authority(context), DocumentIds.of(accountId, entry.path))
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, entry.mimeType ?: FileRepository.mimeFor(entry.name))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.files_open_failed, Toast.LENGTH_SHORT).show()
    }
}
