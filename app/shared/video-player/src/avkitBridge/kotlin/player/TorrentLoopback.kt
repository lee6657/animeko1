/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.parseRangesSpecifier
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.him188.ani.utils.coroutines.IO_
import org.openani.mediamp.source.SeekableInputMediaData
import org.openani.mediamp.source.UriMediaData
import kotlin.concurrent.Volatile
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Expose one torrent file to a URI-based player,
 * on a random port and unguessable path, for precisely the lifetime of the player item.
 */
@OptIn(ExperimentalUuidApi::class)
internal class TorrentLoopback(
    scope: CoroutineScope,
    val source: SeekableInputMediaData,
) : AutoCloseable {
    private val ready = CompletableDeferred<UriMediaData>()
    @Volatile
    var playerData: UriMediaData? = null
        private set

    private val worker = scope.launch(Dispatchers.IO_) {
        try {
            val size = requireNotNull(source.fileLength())
            require(size > 0) { "Empty torrent file" }
            val extension = source.uri.substringAfterLast('.').lowercase()
            val type = when (extension) {
                "mp4", "m4v" -> ContentType.Video.MP4
                "mov" -> ContentType("video", "quicktime")
                "mkv" -> ContentType("video", "x-matroska")
                else -> throw UnsupportedOperationException("Unsupported torrent video container: $extension")
            }
            val path = "/${Uuid.random()}.$extension"
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                routing {
                    get(path) { call.sendVideo(type, size, headOnly = false) }
                    head(path) { call.sendVideo(type, size, headOnly = true) }
                }
            }
            try {
                server.startSuspend()
                val port = server.engine.resolvedConnectors().single().port
                val playback = UriMediaData("http://127.0.0.1:$port$path", extraFiles = source.extraFiles)
                playerData = playback
                ready.complete(playback)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { server.stopSuspend(0, 1000) }
            }
        } catch (failure: Exception) {
            ready.completeExceptionally(failure)
        }
    }.apply {
        invokeOnCompletion {
            ready.cancel()
            source.close()
        }
    }

    suspend fun open(): UriMediaData = ready.await()

    override fun close() = worker.cancel()

    private suspend fun ApplicationCall.sendVideo(type: ContentType, size: Long, headOnly: Boolean) {
        response.header(HttpHeaders.AcceptRanges, "bytes")
        response.header(HttpHeaders.CacheControl, "no-store")
        val header = request.headers[HttpHeaders.Range]
        val bytes = if (header == null) {
            0L until size
        } else {
            parseRangesSpecifier(header)
                ?.takeIf { it.isValid() && it.ranges.size == 1 }
                ?.merge(size)?.singleOrNull()
        }
        if (bytes == null) {
            response.header(HttpHeaders.ContentRange, "bytes */$size")
            respond(HttpStatusCode.RequestedRangeNotSatisfiable)
            return
        }
        val length = bytes.last - bytes.first + 1
        val code = if (header == null) {
            HttpStatusCode.OK
        } else {
            response.header(HttpHeaders.ContentRange, "bytes ${bytes.first}-${bytes.last}/$size")
            HttpStatusCode.PartialContent
        }
        if (headOnly) {
            respond(object : OutgoingContent.NoContent() {
                override val contentType = type
                override val contentLength = length
                override val status = code
            })
            return
        }

        respondBytesWriter(type, code, length) {
            // The player can probe the index while an earlier request is still in flight.
            // Each torrent input has its own cursor; pass the request job to cancel piece waits.
            withContext(Dispatchers.IO_) {
                source.createInput(currentCoroutineContext().job).use { input ->
                    input.seekTo(bytes.first)
                    val buffer = ByteArray(minOf(length, 64 * 1024L).toInt())
                    var remaining = length
                    while (remaining > 0) {
                        ensureActive()
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        check(count > 0) { "Torrent video ended before the requested range" }
                        writeFully(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
        }
    }
}
