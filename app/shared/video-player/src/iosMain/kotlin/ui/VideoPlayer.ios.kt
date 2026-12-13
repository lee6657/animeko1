/*
 * Copyright (C) 2024-2025 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.videoplayer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import me.him188.ani.app.videoplayer.player.AniAVKitMediampPlayer
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.compose.MediampPlayerSurface
import platform.UIKit.UIView

/**
 * Displays a video player itself. There is no control bar or any other UI elements.
 *
 * The size of the video player is undefined by default. It may take the entire screen or vise versa.
 * Please apply a size [Modifier] to control the size of the video player.
 */
@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)
actual fun VideoPlayer(
    player: MediampPlayer,
    modifier: Modifier
) {
    val ios = player as? AniAVKitMediampPlayer
    val playback = ios?.mkv?.collectAsState()?.value
    if (playback == null) {
        MediampPlayerSurface(ios?.avkit ?: player, modifier)
    } else key(playback) {
        UIKitView(
            factory = { playback.decoder.view as UIView },
            modifier = modifier,
            properties = UIKitInteropProperties(interactionMode = null),
        )
    }
}
