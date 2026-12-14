/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.ui.settings.tabs.media

import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.him188.ani.app.domain.media.cache.PlaybackCacheManager
import me.him188.ani.app.domain.media.cache.PlaybackCacheSnapshot
import me.him188.ani.app.ui.foundation.widgets.LocalToaster
import me.him188.ani.app.ui.lang.Lang
import me.him188.ani.app.ui.lang.settings_danmaku_cancel
import me.him188.ani.app.ui.lang.settings_danmaku_confirm
import me.him188.ani.app.ui.lang.settings_media_torrent_unlimited
import me.him188.ani.app.ui.lang.settings_mediasource_retry
import me.him188.ani.app.ui.lang.settings_playback_cache_clear
import me.him188.ani.app.ui.lang.settings_playback_cache_clear_confirm
import me.him188.ani.app.ui.lang.settings_playback_cache_cleared
import me.him188.ani.app.ui.lang.settings_playback_cache_clearing
import me.him188.ani.app.ui.lang.settings_playback_cache_day
import me.him188.ani.app.ui.lang.settings_playback_cache_days
import me.him188.ani.app.ui.lang.settings_playback_cache_empty
import me.him188.ani.app.ui.lang.settings_playback_cache_enabled
import me.him188.ani.app.ui.lang.settings_playback_cache_failed
import me.him188.ani.app.ui.lang.settings_playback_cache_forever
import me.him188.ani.app.ui.lang.settings_playback_cache_limit
import me.him188.ani.app.ui.lang.settings_playback_cache_manual
import me.him188.ani.app.ui.lang.settings_playback_cache_retention
import me.him188.ani.app.ui.lang.settings_playback_cache_unavailable
import me.him188.ani.app.ui.lang.settings_playback_cache_usage
import me.him188.ani.app.ui.lang.settings_playback_cache_video
import me.him188.ani.app.ui.lang.settings_playback_cache_watched
import me.him188.ani.app.ui.settings.framework.components.DropdownItem
import me.him188.ani.app.ui.settings.framework.components.SettingsScope
import me.him188.ani.app.ui.settings.framework.components.SwitchItem
import me.him188.ani.app.ui.settings.framework.components.TextItem
import me.him188.ani.datasources.api.topic.FileSize.Companion.bytes
import me.him188.ani.utils.coroutines.IO_
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.koin.mp.KoinPlatform
import kotlin.coroutines.cancellation.CancellationException

@Composable
internal fun SettingsScope.PlaybackCacheSettings(state: CacheDirectoryGroupState) {
    val manager = remember { KoinPlatform.getKoin().get<PlaybackCacheManager>() }
    val settings = state.mediaCacheSettingsState
    val config by settings

    Group(title = { Text(stringResource(Lang.settings_playback_cache_video)) }) {
        PlaybackCacheUsage(manager)
        HorizontalDividerItem()
        SwitchItem(
            checked = config.playbackCleanupEnabled,
            onCheckedChange = { settings.update(config.copy(playbackCleanupEnabled = it)) },
            title = { Text(stringResource(Lang.settings_playback_cache_enabled)) },
            enabled = !settings.isLoading,
        )
        if (config.playbackCleanupEnabled) {
            DropdownItem(
                selected = { config.playbackLimitGb },
                values = { listOf(2, 5, 10, 20, 0) },
                title = { Text(stringResource(Lang.settings_playback_cache_limit)) },
                itemText = { Text(if (it == 0) stringResource(Lang.settings_media_torrent_unlimited) else "$it GB") },
                onSelect = { settings.update(config.copy(playbackLimitGb = it)) },
            )
            DropdownItem(
                selected = { config.playbackRetentionDays },
                values = { listOf(1, 3, 7, 30, 0) },
                title = { Text(stringResource(Lang.settings_playback_cache_retention)) },
                itemText = {
                    when (it) {
                        0 -> Text(stringResource(Lang.settings_playback_cache_forever))
                        1 -> Text(stringResource(Lang.settings_playback_cache_day))
                        else -> Text(stringResource(Lang.settings_playback_cache_days, it))
                    }
                },
                onSelect = { settings.update(config.copy(playbackRetentionDays = it)) },
            )
            SwitchItem(
                checked = config.deleteWatchedPlayback,
                onCheckedChange = { settings.update(config.copy(deleteWatchedPlayback = it)) },
                title = { Text(stringResource(Lang.settings_playback_cache_watched)) },
            )
        }
    }
}

@Composable
private fun SettingsScope.PlaybackCacheUsage(manager: PlaybackCacheManager) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var snapshot by remember { mutableStateOf<PlaybackCacheSnapshot?>(null) }
    var confirmation by remember { mutableStateOf<PlaybackCacheSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    suspend fun scan(askToClear: Boolean = false) {
        busy = true
        failed = false
        try {
            val current = withContext(Dispatchers.IO_) { manager.inspect() }
            snapshot = current
            if (askToClear) {
                if (current.cleanableBytes > 0L) confirmation = current
                else toaster.toast(getString(Lang.settings_playback_cache_empty))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            snapshot = null
            failed = true
        } finally {
            busy = false
        }
    }

    LaunchedEffect(manager) { scan() }
    TextItem(
        title = { Text(stringResource(Lang.settings_playback_cache_usage)) },
        action = { Text(snapshot?.playbackBytes?.bytes?.toString() ?: "--") },
    )
    TextItem(
        title = { Text(stringResource(Lang.settings_playback_cache_manual)) },
        action = { Text(snapshot?.manualBytes?.bytes?.toString() ?: "--") },
    )
    TextItem(
        title = {
            if (failed) Text(stringResource(Lang.settings_playback_cache_unavailable), color = MaterialTheme.colorScheme.error)
            else Text(stringResource(Lang.settings_playback_cache_clear), color = MaterialTheme.colorScheme.primary)
        },
        onClick = { scope.launch { scan(askToClear = !failed) } },
        onClickEnabled = !busy,
        action = {
            when {
                busy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                failed -> Text(stringResource(Lang.settings_mediasource_retry))
                else -> snapshot?.let { Text(it.cleanableBytes.bytes.toString()) }
            }
        },
    )
    confirmation?.let { confirmed ->
        AlertDialog(
            onDismissRequest = { if (!busy) confirmation = null },
            title = { Text(stringResource(Lang.settings_playback_cache_clear)) },
            text = {
                if (busy) Text(stringResource(Lang.settings_playback_cache_clearing))
                else Text(stringResource(Lang.settings_playback_cache_clear_confirm, confirmed.cleanableBytes.bytes.toString()))
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmation = null }) {
                    Text(stringResource(Lang.settings_danmaku_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        scope.launch {
                            try {
                                // Never expand the set of files after the user has confirmed its size.
                                val released = withContext(Dispatchers.IO_) { manager.clear(confirmed) }
                                toaster.toast(getString(Lang.settings_playback_cache_cleared, released.bytes.toString()))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                toaster.toast(getString(Lang.settings_playback_cache_failed))
                            } finally {
                                confirmation = null
                            }
                            scan()
                        }
                    },
                ) {
                    Text(stringResource(Lang.settings_danmaku_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}
