/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

/** One list for iOS torrent selection, cached filenames, HTTP responses and player routing. */
object IosVideoFormats {
    val mimeTypes: Map<String, String> = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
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
    val extensions: Set<String> = mimeTypes.keys
    val preferVlc: Set<String> = extensions - setOf("mp4", "m4v", "mov")

    /** TorrentMediaData appends a raw filename, where '#' and '?' are not URI delimiters. */
    fun extensionOf(uri: String): String {
        val path = if (uri.startsWith("torrent://") || "://" !in uri) {
            uri
        } else {
            uri.substringBefore('?').substringBefore('#').substringAfter("://").substringAfter('/', "")
        }
        val file = path.substringAfterLast('/').substringAfterLast('\\')
        return file.substringAfterLast('.', "").lowercase().takeIf { it in extensions }.orEmpty()
    }
}
