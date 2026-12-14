/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.domain.player.extension

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.him188.ani.app.domain.episode.EpisodeSession
import me.him188.ani.app.domain.media.cache.PlaybackCacheManager
import org.openani.mediamp.MediampPlayer
import org.openani.mediamp.PlaybackState

/** Keep an episode protected across source changes, pauses and seeks, including cached media. */
class PlaybackCacheExtension(
    private val manager: PlaybackCacheManager,
    private val subjectId: Int,
    private val player: MediampPlayer,
) : PlayerExtension("PlaybackCache") {
    private class Owner {
        var watched: Boolean? = null
    }

    private val lock = Mutex()
    private var current: Owner? = null
    private var closing = false

    override fun onStart(episodeSession: EpisodeSession, backgroundTaskScope: ExtensionBackgroundTaskScope) {
        backgroundTaskScope.launch("Protect") {
            withContext(NonCancellable) {
                lock.withLock {
                    if (closing) return@withLock
                    val previous = current
                    val next = Owner()
                    manager.beginPlayback(next, subjectId, episodeSession.episodeId)
                    current = next
                    // Switching stops the old player before onStart. Protect the new episode
                    // before cleanup can run, especially for two episodes from the same pack.
                    if (previous != null) manager.endPlayback(previous, previous.watched == true)
                }
            }
        }
    }

    override suspend fun onBeforeSwitchEpisode(newEpisodeId: Int) = recordProgress(false)

    override suspend fun onClose() = recordProgress(true)

    private suspend fun recordProgress(close: Boolean) {
        lock.withLock {
            if (close) closing = true
            val owner = current ?: return
            if (owner.watched != null) return
            owner.watched = withContext(Dispatchers.Main.immediate) {
                // iOS clears mediaData on stop, but its derived state flows can still contain
                // the preceding decoder's last frame while the next source is loading.
                if (player.mediaData.first() == null) return@withContext false
                when (player.getCurrentPlaybackState()) {
                    PlaybackState.FINISHED -> true
                    PlaybackState.PLAYING, PlaybackState.PAUSED, PlaybackState.PAUSED_BUFFERING -> {
                        val duration = player.getCurrentMediaProperties()?.durationMillis ?: 0L
                        val position = player.getCurrentPositionMillis()
                        duration > 0 && position in (duration - duration / 10)..duration
                    }
                    else -> false
                }
            }
        }
    }

    /** Closing the view model cancels session jobs before stopPlayback releases the file. */
    suspend fun onPlayerStopped() {
        lock.withLock {
            closing = true
            val owner = current ?: return
            current = null
            manager.endPlayback(owner, owner.watched == true)
        }
    }
}
