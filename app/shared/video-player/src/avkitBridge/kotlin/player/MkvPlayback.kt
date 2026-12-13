/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.openani.mediamp.PlaybackState
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.metadata.MediaProperties
import org.openani.mediamp.source.MediaData

/** A single Swift player and its drawable, confined to the main thread. */
interface MkvDecoder {
    val view: Any
    val positionMs: Long
    val durationMs: Long
    val status: String
    fun open(url: String)
    fun play()
    fun pause()
    fun stop()
    fun seek(ms: Long)
    fun setSpeed(speed: Float)
}

internal class MkvPlayback(
    val data: MediaData,
    val decoder: MkvDecoder,
    url: String,
    scope: CoroutineScope,
    speed: PlaybackSpeed?,
) {
    val state = MutableStateFlow(PlaybackState.READY)
    val properties = MutableStateFlow<MediaProperties?>(null)
    val position = MutableStateFlow(0L)
    private var started = false
    private var paused = false
    private var pendingSeek: Long? = null
    private var desiredSpeed = speed?.value ?: 1f

    init {
        try {
            decoder.open(url)
        } catch (failure: Throwable) {
            decoder.stop()
            throw failure
        }
    }

    private val job = scope.launch {
        if (speed != null) launch {
            speed.valueFlow.collectLatest {
                desiredSpeed = it
                if (started) decoder.setSpeed(it)
            }
        }
        while (isActive) {
            update()
            delay(200)
        }
    }

    // VLC cannot seek to the saved progress until it has opened the container index.
    private fun update() {
        val length = decoder.durationMs
        if (length > 0 && properties.value?.durationMillis != length) {
            properties.value = MediaProperties(durationMillis = length)
        }
        val status = decoder.status
        if (!started && status != "error") return
        if (status == "error" || status == "ended") {
            state.value = if (status == "error") PlaybackState.ERROR else PlaybackState.FINISHED
            started = false
            return
        }
        if (status == "playing" || status == "paused") {
            val target = pendingSeek
            if (target != null && length > 0) {
                pendingSeek = null
                decoder.seek(target.coerceIn(0L, length))
            } else if (target == null) {
                position.value = decoder.positionMs.coerceAtLeast(0)
            }
        }
        state.value = when {
            paused -> PlaybackState.PAUSED
            status == "playing" -> PlaybackState.PLAYING
            else -> PlaybackState.PAUSED_BUFFERING
        }
    }

    fun resume() {
        if (state.value == PlaybackState.FINISHED) seek(0)
        paused = false
        started = true
        state.value = PlaybackState.PAUSED_BUFFERING
        decoder.play()
        decoder.setSpeed(desiredSpeed)
    }

    fun pause() {
        paused = true
        state.value = PlaybackState.PAUSED
        if (started) decoder.pause()
    }

    fun seek(ms: Long) {
        val target = ms.coerceIn(0L, properties.value?.durationMillis ?: Long.MAX_VALUE)
        position.value = target
        if (started && decoder.durationMs > 0 && decoder.status in listOf("playing", "paused")) {
            pendingSeek = null
            decoder.seek(target)
        } else {
            pendingSeek = target
        }
    }

    fun close() {
        job.cancel()
        decoder.stop()
    }
}
