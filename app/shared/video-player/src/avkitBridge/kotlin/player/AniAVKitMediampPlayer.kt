/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import org.openani.mediamp.InternalForInheritanceMediampApi
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.SeekableInputMediaData

@OptIn(InternalForInheritanceMediampApi::class)
class AniAVKitMediampPlayer internal constructor(
    internal val avkit: MediampPlayer,
    private val scope: CoroutineScope,
) : MediampPlayer by avkit {
    private val stream = MutableStateFlow<TorrentLoopback?>(null)

    // Keep the original torrent data visible to download progress and cache observers.
    override val mediaData = avkit.mediaData.map { data ->
        stream.value?.takeIf { data != null && it.playerData === data }?.source ?: data
    }

    override suspend fun setMediaData(data: MediaData) {
        val next = if (data is SeekableInputMediaData && data.uri.startsWith("torrent://")) {
            TorrentLoopback(scope, data)
        } else null
        stream.getAndUpdate { next }?.close()
        try {
            val playable = next?.open() ?: data
            if (stream.value !== next) throw CancellationException("Video was replaced")
            avkit.setMediaData(playable)
        } catch (failure: Throwable) {
            if (next != null && stream.compareAndSet(next, null)) next.close()
            throw failure
        }
    }

    override fun stopPlayback() {
        avkit.stopPlayback()
        stream.getAndUpdate { null }?.close()
    }

    override fun close() {
        avkit.close()
        stream.getAndUpdate { null }?.close()
    }
}
