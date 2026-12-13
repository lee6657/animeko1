/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import org.openani.mediamp.InternalForInheritanceMediampApi
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.SeekableInputMediaData
import org.openani.mediamp.source.UriMediaData

@OptIn(InternalForInheritanceMediampApi::class)
class AniAVKitMediampPlayer internal constructor(
    internal val avkit: MediampPlayer,
    parent: CoroutineScope,
    private val createDecoder: () -> MkvDecoder,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
) : MediampPlayer by avkit {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + main)
    private val stream = MutableStateFlow<TorrentLoopback?>(null)
    internal val mkv = MutableStateFlow<MkvPlayback?>(null)

    private fun <T> active(default: StateFlow<T>, select: (MkvPlayback) -> StateFlow<T>) =
        mkv.flatMapLatest { it?.let(select) ?: default }
            .stateIn(scope, SharingStarted.Eagerly, default.value)

    override val playbackState = active(avkit.playbackState) { it.state }
    override val currentPositionMillis = active(avkit.currentPositionMillis) { it.position }
    override val mediaProperties = active(avkit.mediaProperties) { it.properties }
    override val playbackProgress = mkv.flatMapLatest { playback ->
        if (playback == null) avkit.playbackProgress
        else combine(playback.position, playback.properties) { pos, properties ->
            val duration = properties?.durationMillis ?: 0L
            if (duration > 0) (pos.toFloat() / duration).coerceIn(0f, 1f) else 0f
        }
    }

    // Keep the original torrent data visible to download progress and cache observers.
    override val mediaData: Flow<MediaData?> = mkv.flatMapLatest { playback ->
        if (playback != null) flowOf(playback.data)
        else avkit.mediaData.map { data ->
            stream.value?.takeIf { data != null && it.playerData === data }?.source ?: data
        }
    }

    override fun getCurrentMediaProperties() = when (val active = mkv.value) {
        null -> avkit.getCurrentMediaProperties()
        else -> active.properties.value
    }
    override fun getCurrentPositionMillis() = mkv.value?.position?.value ?: avkit.getCurrentPositionMillis()
    override fun getCurrentPlaybackState() = mkv.value?.state?.value ?: avkit.getCurrentPlaybackState()
    override fun resume() = mkv.value?.resume() ?: avkit.resume()
    override fun pause() = mkv.value?.pause() ?: avkit.pause()
    override fun seekTo(positionMillis: Long) = mkv.value?.seek(positionMillis) ?: avkit.seekTo(positionMillis)
    override fun skip(deltaMillis: Long) = seekTo(getCurrentPositionMillis() + deltaMillis)

    override suspend fun setMediaData(data: MediaData) = withContext(main) {
        mkv.getAndUpdate { null }?.close()
        val next = if (data is SeekableInputMediaData && data.uri.startsWith("torrent://")) {
            TorrentLoopback(scope, data)
        } else null
        stream.getAndUpdate { next }?.close()
        try {
            val playable = next?.open() ?: data
            if (stream.value !== next) throw CancellationException("Video was replaced")
            val uri = (playable as? UriMediaData)?.uri
            if (uri != null && (next != null || uri.startsWith("file:")) && uri.endsWith(".mkv", true)) {
                avkit.stopPlayback()
                mkv.value = MkvPlayback(data, createDecoder(), uri, scope, features[PlaybackSpeed])
            } else {
                avkit.setMediaData(playable)
            }
        } catch (failure: Throwable) {
            if (next != null && stream.compareAndSet(next, null)) next.close()
            throw failure
        }
    }

    override fun stopPlayback() {
        mkv.getAndUpdate { null }?.close()
        avkit.stopPlayback()
        stream.getAndUpdate { null }?.close()
    }

    override fun close() {
        mkv.getAndUpdate { null }?.close()
        avkit.close()
        stream.getAndUpdate { null }?.close()
        scope.cancel()
    }
}
