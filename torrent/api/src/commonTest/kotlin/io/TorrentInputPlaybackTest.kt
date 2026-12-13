/*
 * Copyright (C) 2026 OpenAni and contributors.
 *
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.torrent.io

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import me.him188.ani.app.torrent.api.pieces.PieceList
import me.him188.ani.app.torrent.api.pieces.PieceState
import me.him188.ani.utils.io.SystemPaths
import me.him188.ani.utils.io.createTempFile
import me.him188.ani.utils.io.delete
import me.him188.ani.utils.io.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class TorrentInputPlaybackTest {
    @Test
    fun seekAcrossUnfinishedPiecesInMultiFileTorrent() {
        val file = SystemPaths.createTempFile()
        try {
            file.writeBytes("abcdefghij".encodeToByteArray())
            // Selected episode occupies bytes 102..111, starting midway through piece 25.
            val pieces = PieceList.create(numPieces = 3, initialDataOffset = 100, initialPieceIndex = 25) { 4L }
            with(pieces) { getByPieceIndex(25).state = PieceState.FINISHED }
            val requested = mutableListOf<Int>()
            TorrentInput(
                file, pieces, logicalStartOffset = 102,
                onWait = { piece ->
                    requested.add(piece.pieceIndex)
                    // Completion can arrive before awaitFinished subscribes.
                    with(pieces) { piece.state = PieceState.FINISHED }
                },
            ).use { input ->
                val buf = ByteArray(10)
                assertEquals(2, input.read(buf))
                assertEquals("ab", buf.decodeToString(endIndex = 2))
                assertEquals(emptyList(), requested)

                input.seekTo(7)
                assertEquals(3, input.read(buf))
                assertEquals("hij", buf.decodeToString(endIndex = 3))
                assertEquals(-1, input.read(buf))
                assertEquals(listOf(27), requested)

                input.seekTo(2)
                assertEquals(8, input.read(buf))
                assertEquals("cdefghij", buf.decodeToString(endIndex = 8))
                assertEquals(listOf(27, 26), requested)
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun cancelledPlaybackStopsWaitingForMissingPiece() {
        val file = SystemPaths.createTempFile()
        try {
            val job = Job()
            TorrentInput(
                file, PieceList.create(totalSize = 8, pieceSize = 4),
                size = 8, awaitCoroutineContext = job, onWait = { job.cancel() },
            ).use { input ->
                assertFailsWith<CancellationException> { input.read(ByteArray(8)) }
            }
        } finally {
            file.delete()
        }
    }
}
