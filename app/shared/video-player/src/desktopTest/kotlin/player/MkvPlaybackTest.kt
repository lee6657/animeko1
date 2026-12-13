/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.InternalForInheritanceMediampApi
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.PlaybackState
import org.openani.mediamp.features.playerFeaturesOf
import org.openani.mediamp.metadata.MediaProperties
import org.openani.mediamp.source.MediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MkvPlaybackTest {
    @Test
    fun restoresProgressAfterMetadataThenSwitchesBackToAvkit() = runBlocking {
        val avkit = TestPlayer()
        val decoder = TestDecoder()
        val player = AniAVKitMediampPlayer(
            avkit, this, { decoder }, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        )
        val mkv = TorrentLoopbackTest.TestVideo("torrent://dummy/episode.MKV")
        try {
            withTimeout(5_000) {
                player.setMediaData(mkv)
                assertSame(mkv, player.mediaData.first())
                assertTrue(decoder.opened.startsWith("http://127.0.0.1:"))
                assertTrue(decoder.opened.endsWith(".mkv"))
                assertNull(avkit.mediaData.value)
                player.seekTo(25_000)
                player.resume()
                assertEquals(0, decoder.positionMs)
                decoder.durationMs = 100_000
                while (decoder.positionMs != 25_000L) delay(10)
                assertEquals(.25f, player.playbackProgress.first())
                player.pause()
                assertEquals(PlaybackState.PAUSED, player.getCurrentPlaybackState())
                player.skip(10_000)
                assertEquals(35_000, decoder.positionMs)
                player.resume()
                decoder.status = "ended"
                player.playbackState.first { it == PlaybackState.FINISHED }

                val mp4 = TorrentLoopbackTest.TestVideo()
                player.setMediaData(mp4)
                assertEquals("stopped", decoder.status)
                mkv.closed.await()
                assertTrue((avkit.mediaData.value as UriMediaData).uri.endsWith(".mp4"))
                assertSame(mp4, player.mediaData.first())
                player.stopPlayback()
                mp4.closed.await()
            }
        } finally {
            player.close()
        }
    }

    private class TestDecoder : MkvDecoder {
        override val view = Any()
        override var positionMs = 0L
        override var durationMs = 0L
        override var status = "opening"
        var opened = ""
        override fun open(url: String) { opened = url }
        override fun play() { status = "playing" }
        override fun pause() { status = "paused" }
        override fun stop() { status = "stopped" }
        override fun seek(ms: Long) { positionMs = ms }
        override fun setSpeed(speed: Float) = Unit
    }

    @OptIn(InternalForInheritanceMediampApi::class)
    private class TestPlayer : MediampPlayer {
        override val impl = Any()
        override val mediaData = MutableStateFlow<MediaData?>(null)
        override val mediaProperties = MutableStateFlow<MediaProperties?>(null)
        override val currentPositionMillis = MutableStateFlow(0L)
        override val playbackProgress = flowOf(0f)
        override val playbackState = MutableStateFlow(PlaybackState.CREATED)
        override val features = playerFeaturesOf()
        override fun getCurrentMediaProperties() = mediaProperties.value
        override fun getCurrentPositionMillis() = currentPositionMillis.value
        override fun getCurrentPlaybackState() = playbackState.value
        override suspend fun setMediaData(data: MediaData) { mediaData.value = data }
        override fun resume() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMillis: Long) = Unit
        override fun stopPlayback() { mediaData.value = null }
        override fun close() = Unit
    }
}
