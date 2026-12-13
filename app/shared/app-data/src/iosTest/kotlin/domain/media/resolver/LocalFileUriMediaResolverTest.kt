/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.resolver

import me.him188.ani.app.videoplayer.player.IosVideoFormats
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.topic.ResourceLocation
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalFileUriMediaResolverTest {
    @Test
    fun selectsAndPreservesAllIosVideoExtensions() {
        for (extension in IosVideoFormats.extensions) {
            val file = "Episode 01.${extension.uppercase()}"
            assertEquals(
                file,
                TorrentMediaResolver.selectVideoFileEntry(
                    entries = listOf("Episode 01 credits", "Episode 01.ass", file),
                    getPath = { this },
                    episodeTitles = listOf("credits"),
                    episodeSort = EpisodeSort(1),
                    episodeEp = null,
                ),
            )
            assertEquals(
                ".$extension",
                inferExpectedFileExtension(
                    filePath = "/tmp/$file",
                    fileType = ResourceLocation.LocalFile.FileType.CONTAINED,
                    originalUri = "https://example.com/other.mov",
                ),
            )
        }
    }

    @Test
    fun keepsRealMkvExtensionForContainedFiles() {
        assertEquals(
            ".mkv",
            inferExpectedFileExtension(
                filePath = "/tmp/video-file.mkv",
                fileType = ResourceLocation.LocalFile.FileType.CONTAINED,
                originalUri = null,
            ),
        )
    }

    @Test
    fun infersContainedExtensionFromOriginalUriWhenCacheFileHasNoSuffix() {
        assertEquals(
            ".mkv",
            inferExpectedFileExtension(
                filePath = "/tmp/video-file",
                fileType = ResourceLocation.LocalFile.FileType.CONTAINED,
                originalUri = "https://example.com/video-file.mkv?token=1",
            ),
        )
    }

    @Test
    fun fallsBackToMp4ForSuffixlessContainedFiles() {
        assertEquals(
            ".mp4",
            inferExpectedFileExtension(
                filePath = "/tmp/video-file",
                fileType = ResourceLocation.LocalFile.FileType.CONTAINED,
                originalUri = null,
            ),
        )
    }
}
