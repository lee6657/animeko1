/*
 * Copyright (C) 2024 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.torrent.io

import kotlinx.io.IOException
import me.him188.ani.app.torrent.api.pieces.Piece
import me.him188.ani.app.torrent.api.pieces.PieceList
import me.him188.ani.app.torrent.api.pieces.minOf
import me.him188.ani.utils.io.SystemPath
import me.him188.ani.utils.io.toFile
import org.openani.mediamp.io.SeekableInput
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@Suppress("FunctionName")
@Throws(IOException::class)
actual fun TorrentInput(
    file: SystemPath,
    pieces: PieceList, // must support random access
    logicalStartOffset: Long, // 默认为第一个 piece 开头
    onWait: suspend (Piece) -> Unit,
    bufferSize: Int,
    size: Long,
    awaitCoroutineContext: CoroutineContext,
): SeekableInput =
    TorrentInput(
        RandomAccessFile(file.toFile(), "r"), pieces, logicalStartOffset, onWait, bufferSize, size,
        awaitCoroutineContext = awaitCoroutineContext,
    )

class TorrentInput(
    private val file: RandomAccessFile,
    pieces: PieceList,
    logicalStartOffset: Long = pieces.minOf { it.dataStartOffset },
    onWait: suspend (Piece) -> Unit = { },
    bufferSize: Int = DEFAULT_BUFFER_PER_DIRECTION,
    size: Long,
    awaitCoroutineContext: CoroutineContext = EmptyCoroutineContext,
) : BufferedTorrentInput(file.length(), pieces, logicalStartOffset, onWait, bufferSize, size, awaitCoroutineContext) {
    override fun readFileToBuffer(fileOffset: Long, bufferOffset: Int, length: Int): Int {
        val file = this.file
        file.seek(fileOffset)
        file.readFully(buf, bufferOffset, length)
        return length
    }

    override fun close() {
        super.close()
        file.close()
    }
}
