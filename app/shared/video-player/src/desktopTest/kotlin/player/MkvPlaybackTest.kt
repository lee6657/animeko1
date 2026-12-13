/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MkvPlaybackTest {
    private fun CoroutineScope.newPlayer(avkit: TestPlayer, decoder: () -> TestDecoder) =
        AniAVKitMediampPlayer(avkit, this, decoder, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)

    @Test
    fun routesOnlyRecognizedLocalContainersToVlc() = runBlocking {
        val avkit = TestPlayer()
        val decoders = mutableListOf<TestDecoder>()
        newPlayer(avkit) { TestDecoder().also(decoders::add) }.use { player ->
            for (ext in listOf("MKV", "avi", "webm", "wmv", "flv", "rm", "rmvb", "mpg", "mpeg", "ts", "m2ts", "mts")) {
                val file = UriMediaData("file:///my%20video.$ext")
                player.setMediaData(file)
                assertEquals(file.uri, decoders.last().opened)
                assertNull(avkit.mediaData.value)
            }
            for (ext in listOf("mp4", "m4v", "mov")) {
                val file = UriMediaData("file:///my%20video.$ext")
                player.setMediaData(file)
                assertSame(file, avkit.mediaData.value)
                assertNull(player.mkv.value)
            }
            avkit.setMedia = { error("Cannot open") }
            for (uri in listOf("file:///cache.m3u8", "https://host/a.mkv", "https://host/a.mp4", "https://host/live.m3u8")) {
                assertFailsWith<IllegalStateException> { player.setMediaData(UriMediaData(uri)) }
            }
            assertEquals(12, decoders.size)
        }
    }

    @Test
    fun avkitOpenFailureKeepsTheSameTorrentAliveUntilStop() = runBlocking {
        val avkit = TestPlayer().apply { setMedia = { error("Unsupported codec") } }
        val decoder = TestDecoder()
        val video = TorrentLoopbackTest.TestVideo()
        newPlayer(avkit) { decoder }.use { player ->
            withTimeout(5_000) {
                player.setMediaData(video)
                assertSame(video, player.mediaData.first())
                assertFalse(video.closed.isCompleted)
                assertTrue(decoder.opened.endsWith(".mp4"))
                player.resume()
                assertEquals("playing", decoder.status)
                player.stopPlayback()
                video.closed.await()
                assertEquals("stopped", decoder.status)
            }
        }
    }

    @Test
    fun runtimeFailureRetriesOnceAndPreservesPositionAndPlayIntent() = runBlocking {
        for (paused in listOf(true, false)) {
            val avkit = TestPlayer()
            val decoder = TestDecoder()
            var opens = 0
            newPlayer(avkit) { opens++; decoder }.use { player ->
                withTimeout(5_000) {
                    val observed = mutableListOf<PlaybackState>()
                    val observer = launch { player.playbackState.collect { observed.add(it) } }
                    val file = UriMediaData("file:///episode.MOV")
                    player.setMediaData(file)
                    player.resume()
                    avkit.playbackState.value = PlaybackState.PAUSED_BUFFERING
                    player.playbackState.first { it == PlaybackState.PAUSED_BUFFERING }
                    assertEquals(0, opens)
                    player.seekTo(42_000)
                    if (paused) player.pause()
                    avkit.playbackState.value = PlaybackState.ERROR
                    player.mkv.first { it != null }
                    assertSame(file, player.mediaData.first())
                    assertEquals(42_000, player.getCurrentPositionMillis())
                    if (paused) {
                        assertEquals(PlaybackState.PAUSED, player.getCurrentPlaybackState())
                        assertEquals("opening", decoder.status)
                        player.resume()
                    }
                    decoder.durationMs = 60_000
                    while (decoder.positionMs != 42_000L) delay(10)
                    assertFalse(PlaybackState.ERROR in observed)
                    observer.cancel()
                    decoder.status = "error"
                    player.playbackState.first { it == PlaybackState.ERROR }
                    assertEquals(1, opens)
                }
            }
        }
    }

    @Test
    fun replacingLoadingTorrentDoesNotStartVlc() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val avkit = TestPlayer().apply { setMedia = { entered.complete(Unit); awaitCancellation() } }
        newPlayer(avkit) { error("Unexpected VLC retry") }.use { player ->
            withTimeout(5_000) {
                val video = TorrentLoopbackTest.TestVideo()
                val previous = async { player.setMediaData(video) }
                entered.await()
                avkit.setMedia = {}
                val next = UriMediaData("https://host/next.m3u8")
                player.setMediaData(next)
                assertFailsWith<CancellationException> { previous.await() }
                video.closed.await()
                assertSame(next, player.mediaData.first())
            }
        }
    }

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
        var setMedia: suspend () -> Unit = {}
        override suspend fun setMediaData(data: MediaData) {
            try {
                setMedia()
                playbackState.value = PlaybackState.READY
                mediaData.value = data
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                playbackState.value = PlaybackState.ERROR
                throw failure
            }
        }
        override fun resume() { playbackState.value = PlaybackState.PLAYING }
        override fun pause() { playbackState.value = PlaybackState.PAUSED }
        override fun seekTo(positionMillis: Long) { currentPositionMillis.value = positionMillis }
        override fun stopPlayback() { mediaData.value = null }
        override fun close() = Unit
    }
}
