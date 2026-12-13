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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openani.mediamp.InternalForInheritanceMediampApi
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.PlaybackState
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

    private class AvKitTrial(val data: MediaData, val uri: String) {
        var playWhenReady: Boolean? = null
        var position = 0L
    }

    private var loading: Job? = null
    private var monitor: Job? = null
    private val trial = MutableStateFlow<AvKitTrial?>(null)

    private fun <T> active(default: StateFlow<T>, select: (MkvPlayback) -> StateFlow<T>) =
        mkv.flatMapLatest { it?.let(select) ?: default }
            .stateIn(scope, SharingStarted.Eagerly, default.value)

    // Don't trigger the app's automatic source switch before VLC gets its one attempt.
    private fun visibleState(state: PlaybackState, pending: AvKitTrial?) =
        if (state == PlaybackState.ERROR && pending != null) PlaybackState.PAUSED_BUFFERING else state

    override val playbackState = mkv.flatMapLatest { playback ->
        playback?.state ?: combine(avkit.playbackState, trial, ::visibleState)
    }.stateIn(scope, SharingStarted.Eagerly, avkit.playbackState.value)
    override val currentPositionMillis = active(avkit.currentPositionMillis) { it.position }
    override val mediaProperties = active(avkit.mediaProperties) { it.properties }
    override val playbackProgress = mkv.flatMapLatest { playback ->
        if (playback == null) avkit.playbackProgress
        else combine(playback.position, playback.properties) { pos, properties ->
            val duration = properties?.durationMillis ?: 0L
            if (duration > 0) (pos.toFloat() / duration).coerceIn(0f, 1f) else 0f
        }
    }

    // Keep the original torrent visible to observers across a decoder change.
    private val current = MutableStateFlow<MediaData?>(null)
    override val mediaData: Flow<MediaData?> = current

    override fun getCurrentMediaProperties() = when (val active = mkv.value) {
        null -> avkit.getCurrentMediaProperties()
        else -> active.properties.value
    }
    override fun getCurrentPositionMillis() = mkv.value?.position?.value ?: avkit.getCurrentPositionMillis()
    override fun getCurrentPlaybackState() =
        mkv.value?.state?.value ?: visibleState(avkit.getCurrentPlaybackState(), trial.value)
    override fun resume() {
        trial.value?.playWhenReady = true
        mkv.value?.resume() ?: avkit.resume()
    }
    override fun pause() {
        trial.value?.playWhenReady = false
        mkv.value?.pause() ?: avkit.pause()
    }
    override fun seekTo(positionMillis: Long) {
        trial.value?.position = positionMillis
        mkv.value?.seek(positionMillis) ?: avkit.seekTo(positionMillis)
    }
    override fun skip(deltaMillis: Long) = seekTo(getCurrentPositionMillis() + deltaMillis)

    override suspend fun setMediaData(data: MediaData) = withContext(main) {
        scope.ensureActive()
        reset()
        val request = currentCoroutineContext().job
        loading = request
        val next = if (data is SeekableInputMediaData && data.uri.startsWith("torrent://")) {
            TorrentLoopback(scope, data)
        } else null
        stream.value = next
        try {
            val playable = next?.open() ?: data
            request.ensureActive()
            val uri = (playable as? UriMediaData)?.uri
            val extension = if (uri != null && (next != null || uri.startsWith("file:"))) {
                IosVideoFormats.extensionOf(uri)
            } else ""
            if (uri == null || extension.isEmpty()) {
                avkit.setMediaData(playable)
            } else if (extension in IosVideoFormats.preferVlc) {
                openVlc(data, uri)
            } else {
                tryAvKit(playable, AvKitTrial(data, uri))
            }
            request.ensureActive()
            current.value = data
        } catch (failure: Throwable) {
            if (loading === request) releaseMedia()
            throw failure
        } finally {
            if (loading === request) loading = null
        }
    }

    private suspend fun tryAvKit(playable: MediaData, attempt: AvKitTrial) {
        trial.value = attempt
        try {
            avkit.setMediaData(playable)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // MediaMP throws when AVPlayerItem fails before it reaches ReadyToPlay.
            if (avkit.getCurrentPlaybackState() != PlaybackState.ERROR) throw failure
            openVlc(attempt.data, attempt.uri, attempt)
            return
        }
        currentCoroutineContext().ensureActive()
        // Failures after ReadyToPlay are only reported through the state flow.
        monitor = scope.launch {
            val progress = launch {
                avkit.currentPositionMillis.collect { if (it > 0) attempt.position = it }
            }
            avkit.playbackState.first { it == PlaybackState.ERROR }
            progress.cancel()
            if (trial.value !== attempt) return@launch
            try {
                openVlc(attempt.data, attempt.uri, attempt)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Surface the original AVKit error if the replacement decoder cannot open.
                trial.value = null
            }
        }
    }

    private fun openVlc(data: MediaData, uri: String, attempt: AvKitTrial? = null) {
        val playback = MkvPlayback(data, createDecoder(), uri, scope, features[PlaybackSpeed])
        mkv.value = playback
        if (attempt != null) {
            val position = avkit.getCurrentPositionMillis().takeIf { it > 0 } ?: attempt.position
            if (position > 0) playback.seek(position)
            when (attempt.playWhenReady) {
                true -> playback.resume()
                false -> playback.pause()
                null -> Unit
            }
        }
        trial.value = null
        avkit.stopPlayback()
    }

    private fun releaseMedia() {
        monitor?.cancel()
        monitor = null
        trial.value = null
        current.value = null
        mkv.getAndUpdate { null }?.close()
        stream.getAndUpdate { null }?.close()
    }

    private fun reset() {
        loading?.cancel()
        loading = null
        releaseMedia()
    }

    override fun stopPlayback() {
        reset()
        avkit.stopPlayback()
    }

    override fun close() {
        reset()
        avkit.close()
        scope.cancel()
    }
}
