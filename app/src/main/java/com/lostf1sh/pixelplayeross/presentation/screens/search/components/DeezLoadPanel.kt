package com.lostf1sh.pixelplayeross.presentation.screens.search.components

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.PlaylistPlay
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.data.deezload.BotButton
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadQuality
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadQueueItem
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadSearchKind
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadTaskStatus
import com.lostf1sh.pixelplayeross.data.deezload.DeezLoadZipNaming
import com.lostf1sh.pixelplayeross.data.deezload.DeezerCatalogItem
import com.lostf1sh.pixelplayeross.data.deezload.TelegramAuthState
import com.lostf1sh.pixelplayeross.presentation.components.SmartImage
import com.lostf1sh.pixelplayeross.presentation.viewmodel.DeezLoadViewModel
import racra.compose.smooth_corner_rect_library.AbsoluteSmoothCornerShape

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DeezLoadPanel(
    viewModel: DeezLoadViewModel,
    searchQuery: String,
    bottomBarHeight: Dp,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val authState by viewModel.authState.collectAsStateWithLifecycle()
    val quality by viewModel.quality.collectAsStateWithLifecycle()
    val zipNaming by viewModel.zipNaming.collectAsStateWithLifecycle()
    val isSyncingSettings by viewModel.isSyncingBotSettings.collectAsStateWithLifecycle()
    val queue by viewModel.queue.collectAsStateWithLifecycle()
    val catalogState by viewModel.catalogState.collectAsStateWithLifecycle()

    var showSettingsSheet by remember { mutableStateOf(false) }
    var showBulkDialog by remember { mutableStateOf(false) }
    var showQueueOnly by remember { mutableStateOf(false) }

    val activeQueueCount = queue.count { !it.status.isTerminal }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        // Top status & quick actions bar
        Surface(
            shape = AbsoluteSmoothCornerShape(22.dp, 60),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.deezload_header_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val statusLabel = when (authState) {
                        is TelegramAuthState.Ready -> stringResource(R.string.deezload_status_connected, quality.badgeText)
                        is TelegramAuthState.Connecting -> stringResource(R.string.deezload_status_connecting)
                        is TelegramAuthState.NeedsCredentials -> stringResource(R.string.deezload_status_needs_creds)
                        is TelegramAuthState.WaitPhoneNumber,
                        is TelegramAuthState.WaitCode,
                        is TelegramAuthState.WaitPassword -> stringResource(R.string.deezload_status_needs_login)
                        is TelegramAuthState.Error -> (authState as TelegramAuthState.Error).message
                    }
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (authState is TelegramAuthState.Ready) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                FilledTonalButton(
                    onClick = { showBulkDialog = true },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.PlaylistAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.deezload_bulk_button),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                if (queue.isNotEmpty()) {
                    FilterChip(
                        selected = showQueueOnly,
                        onClick = { showQueueOnly = !showQueueOnly },
                        label = {
                            Text(
                                text = if (activeQueueCount > 0) "${queue.size} ($activeQueueCount)" else "${queue.size}",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    )
                }

                FilledTonalIconButton(onClick = {
                    if (authState == TelegramAuthState.Ready) {
                        viewModel.refreshBotSettings()
                    }
                    showSettingsSheet = true
                }) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = stringResource(R.string.deezload_settings_cd)
                    )
                }
            }
        }

        // Filter row (Track / Album / Playlist / Artist) + Batch bar when selected
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            DeezLoadSearchKind.entries.forEach { kind ->
                val label = when (kind) {
                    DeezLoadSearchKind.TRACK -> stringResource(R.string.deezload_kind_tracks)
                    DeezLoadSearchKind.ALBUM -> stringResource(R.string.deezload_kind_albums)
                    DeezLoadSearchKind.PLAYLIST -> stringResource(R.string.deezload_kind_playlists)
                    DeezLoadSearchKind.ARTIST -> stringResource(R.string.deezload_kind_artists)
                }
                FilterChip(
                    selected = !showQueueOnly && catalogState.searchKind == kind,
                    onClick = {
                        showQueueOnly = false
                        viewModel.selectSearchKind(kind)
                    },
                    label = { Text(label) }
                )
            }
        }

        if (catalogState.selectedIds.isNotEmpty() && !showQueueOnly) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.deezload_selected_count, catalogState.selectedIds.size),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { viewModel.selectAllCatalogResults() }) {
                        Text(stringResource(R.string.deezload_select_all))
                    }
                    TextButton(onClick = { viewModel.clearCatalogSelection() }) {
                        Text(stringResource(R.string.cancel))
                    }
                    Button(onClick = {
                        val added = viewModel.downloadSelectedCatalogItems()
                        Toast.makeText(
                            context,
                            context.getString(R.string.deezload_added_to_queue, added),
                            Toast.LENGTH_SHORT
                        ).show()
                    }) {
                        Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.deezload_download_selected))
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = bottomBarHeight + 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (authState != TelegramAuthState.Ready) {
                item(key = "telegram_auth_card") {
                    TelegramAuthCard(authState = authState, viewModel = viewModel)
                }
            }

            if (viewModel.looksLikeSupportedMusicUrl(searchQuery) && !showQueueOnly) {
                item(key = "direct_url_banner") {
                    Surface(
                        shape = AbsoluteSmoothCornerShape(20.dp, 60),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Link,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.deezload_direct_link_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = searchQuery.trim(),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                )
                            }
                            Button(onClick = {
                                val count = viewModel.enqueueBulkText(searchQuery)
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.deezload_added_to_queue, count),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }) {
                                Text(stringResource(R.string.cloud_download_action))
                            }
                        }
                    }
                }
            }

            // Show queue items prominently at top when queue tab selected OR when idle OR when tasks require action
            val visibleQueue = when {
                showQueueOnly -> queue.reversed()
                searchQuery.isBlank() -> queue.reversed()
                else -> queue.filter { !it.status.isTerminal || it.status == DeezLoadTaskStatus.ACTION_REQUIRED }.reversed()
            }

            if (visibleQueue.isNotEmpty()) {
                item(key = "queue_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = stringResource(R.string.deezload_queue_title, visibleQueue.size),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        if (queue.any { it.status == DeezLoadTaskStatus.COMPLETED || it.status == DeezLoadTaskStatus.CANCELLED }) {
                            TextButton(onClick = { viewModel.clearCompletedTasks() }) {
                                Text(stringResource(R.string.deezload_clear_done))
                            }
                        }
                    }
                }
                items(items = visibleQueue, key = { "q_${it.id}" }) { task ->
                    DeezLoadQueueCard(
                        item = task,
                        onCancel = { viewModel.cancelTask(task.id) },
                        onRetry = { viewModel.retryTask(task.id) },
                        onClickCallback = { btn -> viewModel.clickPromptButton(task.id, btn) },
                        onOpenUrl = { url ->
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }
                        }
                    )
                }
            }

            if (!showQueueOnly) {
                when {
                    catalogState.isSearching -> {
                        item(key = "loading_search") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator()
                            }
                        }
                    }

                    catalogState.error != null -> {
                        item(key = "search_error") {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = catalogState.error.orEmpty(),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    }

                    searchQuery.isBlank() && visibleQueue.isEmpty() -> {
                        item(key = "idle_hint") {
                            DeezLoadEmptyHintCard(onOpenBulk = { showBulkDialog = true })
                        }
                    }

                    catalogState.results.isEmpty() && searchQuery.isNotBlank() && !viewModel.looksLikeSupportedMusicUrl(searchQuery) -> {
                        item(key = "no_deezer_results") {
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(18.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.search_no_results_for_query, searchQuery),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    FilledTonalButton(onClick = {
                                        val count = viewModel.enqueueBulkText(searchQuery)
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.deezload_added_to_queue, count),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }) {
                                        Text(stringResource(R.string.deezload_send_raw_to_bot))
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        items(
                            items = catalogState.results,
                            key = { "${it.kind.name}_${it.id}" }
                        ) { item ->
                            val isSelected = item.id in catalogState.selectedIds
                            DeezerCatalogCard(
                                item = item,
                                selected = isSelected,
                                selectionActive = catalogState.selectedIds.isNotEmpty(),
                                onToggleSelect = { viewModel.toggleCatalogSelection(item.id) },
                                onDownload = {
                                    viewModel.downloadCatalogItem(item)
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.deezload_added_to_queue, 1),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettingsSheet) {
        DeezLoadSettingsSheet(
            authState = authState,
            currentQuality = quality,
            currentNaming = zipNaming,
            isSyncing = isSyncingSettings,
            onSelectQuality = { viewModel.applyBotSettings(quality = it) },
            onSelectNaming = { viewModel.applyBotSettings(naming = it) },
            onLogout = { viewModel.logoutTelegram() },
            onResetCreds = { viewModel.resetTelegramCredentials() },
            onDismiss = { showSettingsSheet = false }
        )
    }

    if (showBulkDialog) {
        DeezLoadBulkDialog(
            onSubmit = { rawText ->
                val count = viewModel.enqueueBulkText(rawText)
                showBulkDialog = false
                if (count > 0) {
                    showQueueOnly = true
                    Toast.makeText(
                        context,
                        context.getString(R.string.deezload_added_to_queue, count),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onDismiss = { showBulkDialog = false }
        )
    }
}

@Composable
private fun TelegramAuthCard(
    authState: TelegramAuthState,
    viewModel: DeezLoadViewModel
) {
    val context = LocalContext.current
    val authError by viewModel.authError.collectAsStateWithLifecycle()
    var apiIdInput by rememberSaveable { mutableStateOf("") }
    var apiHashInput by rememberSaveable { mutableStateOf("") }
    var phoneInput by rememberSaveable { mutableStateOf("") }
    var codeInput by rememberSaveable { mutableStateOf("") }
    var passwordInput by rememberSaveable { mutableStateOf("") }

    Surface(
        shape = AbsoluteSmoothCornerShape(22.dp, 60),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.deezload_telegram_setup_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )

            if (!authError.isNullOrBlank()) {
                Text(
                    text = authError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            when (authState) {
                is TelegramAuthState.NeedsCredentials -> {
                    Text(
                        text = stringResource(R.string.deezload_creds_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                    )
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://my.telegram.org/apps")))
                        }
                    }) {
                        Icon(Icons.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("my.telegram.org/apps")
                    }
                    OutlinedTextField(
                        value = apiIdInput,
                        onValueChange = { apiIdInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text("API ID") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = apiHashInput,
                        onValueChange = { apiHashInput = it },
                        label = { Text("API Hash") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.submitCredentials(apiIdInput, apiHashInput) },
                        enabled = apiIdInput.isNotBlank() && apiHashInput.trim().length >= 16,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.deezload_continue))
                    }
                }

                is TelegramAuthState.Connecting -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.deezload_status_connecting))
                    }
                }

                is TelegramAuthState.WaitPhoneNumber -> {
                    Text(
                        text = stringResource(R.string.deezload_phone_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = phoneInput,
                        onValueChange = { phoneInput = it },
                        label = { Text(stringResource(R.string.deezload_phone_label)) },
                        placeholder = { Text("+79991234567") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.submitPhoneNumber(phoneInput) },
                        enabled = phoneInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.deezload_send_code))
                    }
                }

                is TelegramAuthState.WaitCode -> {
                    Text(
                        text = stringResource(R.string.deezload_code_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = codeInput,
                        onValueChange = { codeInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text(stringResource(R.string.deezload_code_label)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.submitCode(codeInput) },
                        enabled = codeInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.deezload_verify_code))
                    }
                }

                is TelegramAuthState.WaitPassword -> {
                    if (!authState.hint.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.deezload_2fa_hint_prefix, authState.hint),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    OutlinedTextField(
                        value = passwordInput,
                        onValueChange = { passwordInput = it },
                        label = { Text(stringResource(R.string.deezload_2fa_label)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.submitPassword(passwordInput) },
                        enabled = passwordInput.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.deezload_unlock))
                    }
                }

                is TelegramAuthState.Error -> {
                    Text(
                        text = authState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    OutlinedButton(onClick = { viewModel.resetTelegramCredentials() }) {
                        Text(stringResource(R.string.deezload_reset_credentials))
                    }
                }

                TelegramAuthState.Ready -> Unit
            }
        }
    }
}

@Composable
private fun DeezerCatalogCard(
    item: DeezerCatalogItem,
    selected: Boolean,
    selectionActive: Boolean,
    onToggleSelect: () -> Unit,
    onDownload: () -> Unit
) {
    Surface(
        shape = AbsoluteSmoothCornerShape(18.dp, 60),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggleSelect() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (selectionActive) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onToggleSelect() }
                )
            }

            if (!item.artworkUrl.isNullOrBlank()) {
                SmartImage(
                    model = item.artworkUrl,
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(52.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        val icon = when (item.kind) {
                            DeezLoadSearchKind.TRACK -> Icons.Rounded.MusicNote
                            DeezLoadSearchKind.ALBUM -> Icons.Rounded.Album
                            DeezLoadSearchKind.PLAYLIST -> Icons.Rounded.PlaylistPlay
                            DeezLoadSearchKind.ARTIST -> Icons.Rounded.Person
                        }
                        Icon(icon, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (item.subtitle.isNotBlank()) {
                    Text(
                        text = item.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            FilledTonalIconButton(onClick = onDownload) {
                Icon(
                    imageVector = Icons.Rounded.CloudDownload,
                    contentDescription = stringResource(R.string.cloud_download_action)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeezLoadQueueCard(
    item: DeezLoadQueueItem,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onClickCallback: (BotButton.CallbackButton) -> Unit,
    onOpenUrl: (String) -> Unit
) {
    Surface(
        shape = AbsoluteSmoothCornerShape(18.dp, 60),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (item.status) {
                    DeezLoadTaskStatus.COMPLETED -> Icon(
                        Icons.Rounded.CheckCircle,
                        null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    DeezLoadTaskStatus.FAILED -> Icon(
                        Icons.Rounded.ErrorOutline,
                        null,
                        tint = MaterialTheme.colorScheme.error
                    )
                    DeezLoadTaskStatus.ACTION_REQUIRED -> Icon(
                        Icons.Rounded.ErrorOutline,
                        null,
                        tint = MaterialTheme.colorScheme.tertiary
                    )
                    else -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val detail = item.error ?: item.statusDetail ?: item.subtitle
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                when {
                    !item.status.isTerminal && item.status != DeezLoadTaskStatus.ACTION_REQUIRED -> {
                        IconButton(onClick = onCancel) {
                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.cancel))
                        }
                    }
                    item.status == DeezLoadTaskStatus.FAILED || item.status == DeezLoadTaskStatus.ACTION_REQUIRED -> {
                        IconButton(onClick = onRetry) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.cloud_download_retry))
                        }
                    }
                    item.status == DeezLoadTaskStatus.COMPLETED -> {
                        Icon(
                            Icons.Rounded.DoneAll,
                            null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (item.status == DeezLoadTaskStatus.DOWNLOADING_FILE || item.status == DeezLoadTaskStatus.EXTRACTING) {
                LinearProgressIndicator(
                    progress = { (item.progressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            val prompt = item.botPrompt
            if (prompt != null) {
                if (!prompt.imagePath.isNullOrBlank()) {
                    SmartImage(
                        model = java.io.File(prompt.imagePath),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                }
                Text(
                    text = prompt.messageText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    prompt.buttons.forEach { btn ->
                        when (btn) {
                            is BotButton.UrlButton -> FilledTonalButton(onClick = { onOpenUrl(btn.url) }) {
                                Icon(Icons.Rounded.OpenInNew, null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(btn.text)
                            }
                            is BotButton.CallbackButton -> OutlinedButton(onClick = { onClickCallback(btn) }) {
                                Text(btn.text)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeezLoadEmptyHintCard(onOpenBulk: () -> Unit) {
    Surface(
        shape = AbsoluteSmoothCornerShape(22.dp, 60),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.deezload_empty_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.deezload_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FilledTonalButton(onClick = onOpenBulk) {
                Icon(Icons.Rounded.PlaylistAdd, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.deezload_bulk_button))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeezLoadSettingsSheet(
    authState: TelegramAuthState,
    currentQuality: DeezLoadQuality,
    currentNaming: DeezLoadZipNaming,
    isSyncing: Boolean,
    onSelectQuality: (DeezLoadQuality) -> Unit,
    onSelectNaming: (DeezLoadZipNaming) -> Unit,
    onLogout: () -> Unit,
    onResetCreds: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.deezload_settings_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                if (isSyncing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }

            Text(
                text = stringResource(R.string.deezload_quality_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            DeezLoadQuality.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectQuality(option) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = option == currentQuality,
                        onClick = { onSelectQuality(option) }
                    )
                    Text(text = option.displayName, style = MaterialTheme.typography.bodyMedium)
                }
            }

            HorizontalDivider()

            Text(
                text = stringResource(R.string.deezload_zip_naming_section),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            DeezLoadZipNaming.entries.forEach { option ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelectNaming(option) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(
                        selected = option == currentNaming,
                        onClick = { onSelectNaming(option) }
                    )
                    Text(text = option.displayName, style = MaterialTheme.typography.bodySmall)
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (authState == TelegramAuthState.Ready) {
                    OutlinedButton(
                        onClick = onLogout,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(stringResource(R.string.deezload_logout))
                    }
                }
                OutlinedButton(
                    onClick = onResetCreds,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(stringResource(R.string.deezload_reset_credentials))
                }
            }
        }
    }
}

@Composable
private fun DeezLoadBulkDialog(
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var bulkText by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.deezload_bulk_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.deezload_bulk_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = bulkText,
                    onValueChange = { bulkText = it },
                    minLines = 5,
                    maxLines = 10,
                    placeholder = {
                        Text("https://www.deezer.com/track/...\nhttps://www.deezer.com/album/...\nDaft Punk - Instant Crush")
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(bulkText) },
                enabled = bulkText.isNotBlank()
            ) {
                Text(stringResource(R.string.deezload_bulk_enqueue))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
