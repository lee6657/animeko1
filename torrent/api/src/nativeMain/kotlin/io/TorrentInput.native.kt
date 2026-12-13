/*
 * Copyright (C) 2024 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.torrent.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.io.IOException
import me.him188.ani.app.torrent.api.pieces.Piece
import me.him188.ani.app.torrent.api.pieces.PieceList
import me.him188.ani.utils.io.SystemPath
import me.him188.ani.utils.io.length
import org.openani.mediamp.io.SeekableInput
import platform.posix.EINTR
import platform.posix.O_RDONLY
import platform.posix.close
import platform.posix.errno
import platform.posix.open
import platform.posix.pread
import kotlin.coroutines.CoroutineContext

/**
 * @param pieces The corresponding pieces of the [file], must contain all bytes in the [file]. 不需要排序.
 * @param logicalStartOffset 逻辑上的偏移量, 也就是当 seek `k` 时, 实际上是在 `logicalStartOffset + k` 处.
 */
@Suppress("FunctionName")
@OptIn(ExperimentalForeignApi::class)
@Throws(IOException::class)
actual fun TorrentInput(
    file: SystemPath,
    pieces: PieceList,
    logicalStartOffset: Long,
    onWait: suspend (Piece) -> Unit,
    bufferSize: Int,
    size: Long,
    awaitCoroutineContext: CoroutineContext,
): SeekableInput = object : BufferedTorrentInput(
    file.length(), pieces, logicalStartOffset, onWait, bufferSize, size, awaitCoroutineContext,
) {
    private val fd = open(file.toString(), O_RDONLY).also {
        if (it < 0) throw IOException("Cannot open torrent file (errno=$errno)")
    }

    override fun readFileToBuffer(fileOffset: Long, bufferOffset: Int, length: Int): Int {
        buf.usePinned { pinned ->
            var copied = 0
            while (copied < length) {
                val count = pread(
                    fd, pinned.addressOf(bufferOffset + copied), (length - copied).convert(), fileOffset + copied,
                ).toInt()
                when {
                    count > 0 -> copied += count
                    count == 0 -> throw IOException("Unexpected EOF in a completed torrent piece at ${fileOffset + copied}")
                    errno != EINTR -> throw IOException("Cannot read torrent file (errno=$errno)")
                }
            }
        }
        return length
    }

    override fun close() {
        if (closed) return
        super.close()
        close(fd)
    }
}
