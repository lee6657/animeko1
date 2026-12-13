/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.openani.mediamp.ExperimentalMediampApi
import org.openani.mediamp.io.SeekableInput
import org.openani.mediamp.source.MediaExtraFiles
import org.openani.mediamp.source.SeekableInputMediaData
import java.net.HttpURLConnection
import java.io.IOException
import java.net.Proxy
import java.net.URI
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TorrentLoopbackTest {
    @Test
    fun servesPlayerProbesAndSeeks() = runBlocking {
        val video = TestVideo()
        TorrentLoopback(this, video).use { server ->
            val uri = URI(server.open().uri)
            assertEquals("127.0.0.1", uri.host)
            uri.request(method = "HEAD") {
                assertEquals(200, responseCode)
                assertEquals(video.fileLength(), contentLengthLong)
                assertEquals("bytes", getHeaderField("Accept-Ranges"))
                assertEquals("video/mp4", contentType)
            }
            fun checkRange(header: String, first: Int, last: Int) = uri.request(header) {
                assertEquals(206, responseCode)
                assertEquals("bytes $first-$last/${video.fileLength()}", getHeaderField("Content-Range"))
                assertEquals(last - first + 1, contentLength)
                assertContentEquals(video.bytes.copyOfRange(first, last + 1), inputStream.readBytes())
            }
            checkRange("bytes=0-1", 0, 1)
            checkRange("bytes=-200", 99800, 99999)
            checkRange("bytes=12345-", 12345, 99999)
            checkRange("bytes=45-100000", 45, 99999)
            uri.request("bytes=100000-") {
                assertEquals(416, responseCode)
                assertEquals("bytes */100000", getHeaderField("Content-Range"))
            }
            uri.request {
                assertEquals(200, responseCode)
                assertContentEquals(video.bytes, inputStream.readBytes())
            }
            uri.resolve("/unrelated.mp4").request { assertEquals(404, responseCode) }
        }
        withTimeout(5_000) { video.closed.await() }
    }

    @Test
    fun servesMatroskaHeaderAndCues() = runBlocking {
        val video = TestVideo("torrent://dummy/episode.MkV")
        // Simulate a demuxer reading the EBML header, then seeking to the Matroska Cues element.
        val header = "1a45dfa3a34286810142f7810142f2810442f381084282886d6174726f736b614287810442858102".hexToByteArray()
        val cues = "1c53bb6b8dbb8bb38100b786f78101f18124".hexToByteArray()
        header.copyInto(video.bytes)
        cues.copyInto(video.bytes, video.bytes.size - cues.size)
        TorrentLoopback(this, video).use { server ->
            val uri = URI(server.open().uri)
            assertEquals("mkv", uri.path.substringAfterLast('.'))
            uri.request("bytes=0-${header.lastIndex}") {
                assertEquals(206, responseCode)
                assertEquals("video/x-matroska", contentType)
                assertContentEquals(header, inputStream.readBytes())
            }
            uri.request("bytes=-${cues.size}") {
                assertEquals(206, responseCode)
                assertEquals("bytes 99982-99999/100000", getHeaderField("Content-Range"))
                assertContentEquals(cues, inputStream.readBytes())
            }
        }
        withTimeout(5_000) { video.closed.await() }
    }

    @Test
    fun servesAdditionalVideoContainers() = runBlocking {
        val cases = mapOf(
            "m4v" to "video/mp4",
            "mov" to "video/quicktime",
            "avi" to "video/x-msvideo",
            "webm" to "video/webm",
            "wmv" to "video/x-ms-wmv",
            "flv" to "video/x-flv",
            "rm" to "application/vnd.rn-realmedia",
            "rmvb" to "application/vnd.rn-realmedia-vbr",
            "mpg" to "video/mpeg",
            "mpeg" to "video/mpeg",
            "ts" to "video/mp2t",
            "m2ts" to "video/mp2t",
            "mts" to "video/mp2t",
        )
        for ((extension, mime) in cases) {
            val video = TestVideo("torrent://dummy/Episode #01.${extension.uppercase()}")
            TorrentLoopback(this, video).use { server ->
                val uri = URI(server.open().uri)
                assertEquals(extension, uri.path.substringAfterLast('.'))
                uri.request("bytes=17-19") {
                    assertEquals(206, responseCode)
                    assertEquals(mime, contentType)
                    assertContentEquals(video.bytes.copyOfRange(17, 20), inputStream.readBytes())
                }
            }
            withTimeout(5_000) { video.closed.await() }
        }
    }

    @Test
    fun recognizesOnlyVideoFileExtensions() {
        assertEquals("avi", IosVideoFormats.extensionOf("https://anime.example/Ep.AVI?token=.mp4#time"))
        assertEquals("m2ts", IosVideoFormats.extensionOf("file:///cache/Ep.M2ts"))
        assertEquals("", IosVideoFormats.extensionOf("https://cdn.webm"))
        assertEquals("", IosVideoFormats.extensionOf("https://cdn.example/stream?source=file.ts"))
        assertEquals("", IosVideoFormats.extensionOf("torrent://dummy/credits"))
        assertEquals("", IosVideoFormats.extensionOf("file:///cache/file.mkv.ass"))
        assertEquals(setOf("mp4", "m4v", "mov"), IosVideoFormats.extensions - IosVideoFormats.preferVlc)
    }

    @Test
    fun unsupportedContainersReleaseTorrent() = runBlocking {
        val video = TestVideo("torrent://dummy/test.ass")
        val server = TorrentLoopback(this, video)
        assertFailsWith<UnsupportedOperationException> { server.open() }
        withTimeout(5_000) { video.closed.await() }
    }

    @Test
    fun closingCancelsWaitingPieceReads() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val video = object : TestVideo() {
            override suspend fun createInput(coroutineContext: CoroutineContext): SeekableInput {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        val server = TorrentLoopback(this, video)
        val uri = URI(server.open().uri)
        val request = async(Dispatchers.IO) {
            try {
                uri.request("bytes=0-1") { inputStream.readBytes() }
            } catch (_: IOException) {
                // The server is deliberately closed without sending the response body.
            }
        }
        withTimeout(5_000) {
            started.await()
            server.close()
            cancelled.await()
            video.closed.await()
            request.await()
        }
    }

    private fun URI.request(
        range: String? = null,
        method: String = "GET",
        verify: HttpURLConnection.() -> Unit,
    ) {
        val connection = toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            if (range != null) connection.setRequestProperty("Range", range)
            connection.verify()
        } finally {
            connection.disconnect()
        }
    }

    @OptIn(ExperimentalMediampApi::class)
    internal open class TestVideo(override val uri: String = "torrent://dummy/test.MP4") : SeekableInputMediaData {
        val bytes = ByteArray(100_000) { it.toByte() }
        val closed = CompletableDeferred<Unit>()
        override val extraFiles = MediaExtraFiles.EMPTY
        override val options = emptyList<String>()
        override fun fileLength() = bytes.size.toLong()
        override fun close() {
            closed.complete(Unit)
        }

        override suspend fun createInput(coroutineContext: CoroutineContext): SeekableInput = object : SeekableInput {
            override val size = fileLength()
            override val bytesRemaining get() = size - position
            override var position = 0L
            override fun seekTo(position: Long) {
                this.position = position
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = minOf(length, bytesRemaining.toInt(), 3000)
                if (count == 0) return -1
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                position += count
                return count
            }

            override fun close() = Unit
        }
    }
}
