/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.domain.media.cache

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import me.him188.ani.app.data.models.preference.MediaCacheSettings
import me.him188.ani.app.domain.episode.GetEpisodeCollectionTypeUseCase
import me.him188.ani.app.domain.media.cache.storage.TorrentMediaCacheStorage
import me.him188.ani.datasources.api.topic.UnifiedCollectionType
import me.him188.ani.utils.coroutines.IO_
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import kotlin.time.Clock

class PlaybackCacheSnapshot internal constructor(
    val playbackBytes: Long,
    val manualBytes: Long,
    internal val groups: List<PlaybackGroup>,
) {
    val cleanableBytes = groups.sumOf { it.bytes }
}

internal data class EpisodeKey(val subject: String, val episode: String)

private val MediaCache.episodeKey get() = EpisodeKey(metadata.subjectId, metadata.episodeId)

internal class PlaybackGroup(
    val storage: TorrentMediaCacheStorage,
    val entries: List<MediaCache>,
    val bytes: Long,
) {
    val episodes = entries.map { it.episodeKey }.toSet()
    val newest = entries.maxOf { it.metadata.creationTime }
}

/** A torrent directory is indivisible. Age and watched status must apply to every member. */
internal data class PlaybackCandidate<T>(
    val value: T,
    val bytes: Long,
    val newest: Long,
    val watched: Boolean,
)

internal fun <T> cleanupPlan(
    settings: MediaCacheSettings,
    candidates: List<PlaybackCandidate<T>>,
    now: Long,
): List<T> {
    if (!settings.playbackCleanupEnabled) return emptyList()
    val maxBytes = settings.playbackLimitGb.takeIf { it > 0 }?.times(1024L * 1024 * 1024)
    val cutoff = settings.playbackRetentionDays.takeIf { it > 0 }?.let { now - it * 86_400_000L }
    val (expired, retained) = candidates.partition {
        (settings.deleteWatchedPlayback && it.watched) ||
            (cutoff != null && it.newest in 1L..cutoff)
    }
    val result = expired.mapTo(mutableListOf()) { it.value }
    if (maxBytes == null) return result
    var remaining = retained.sumOf { it.bytes }
    for (item in retained.sortedWith(compareByDescending<PlaybackCandidate<T>> { it.watched }.thenBy { it.newest })) {
        if (remaining <= maxBytes) break
        if (item.bytes <= 0) continue
        result.add(item.value)
        remaining -= item.bytes
    }
    return result
}

class PlaybackCacheManager(
    private val cacheManager: MediaCacheManager,
    private val settings: Flow<MediaCacheSettings>,
    private val collection: GetEpisodeCollectionTypeUseCase,
    private val scope: CoroutineScope,
) {
    private val log = logger<PlaybackCacheManager>()
    private val active = mutableMapOf<Any, EpisodeKey>()
    private val completed = mutableSetOf<EpisodeKey>()
    private val playbackLock = Mutex()
    private val cleanupLock = Mutex()
    private val requests = Channel<Unit>(Channel.CONFLATED)

    fun start() {
        scope.launch {
            settings.distinctUntilChanged().collect { requests.trySend(Unit) }
        }
        scope.launch(Dispatchers.IO_) {
            while (isActive) {
                withTimeoutOrNull(5 * 60_000L) { requests.receive() }
                // Coalesce startup restores, successive setting changes and episode switches.
                delay(1500)
                try {
                    val config = settings.first()
                    if (config.playbackCleanupEnabled) cleanupLock.withLock { autoClean(config) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn { "Could not clean playback caches: $e" }
                }
            }
        }
    }

    suspend fun beginPlayback(owner: Any, subjectId: Int, episodeId: Int) {
        playbackLock.withLock { active[owner] = EpisodeKey(subjectId.toString(), episodeId.toString()) }
    }

    suspend fun endPlayback(owner: Any, watched: Boolean) {
        playbackLock.withLock {
            val episode = active.remove(owner) ?: return
            if (watched) completed.add(episode)
        }
        requests.trySend(Unit)
    }

    suspend fun inspect(): PlaybackCacheSnapshot {
        val all = cacheManager.findAllCaches { !it.isDeleted.value }
        val sizes = all.associateWith { cache ->
            val bytes = withTimeoutOrNull(1500) { cache.fileStats.first().downloadedBytes }
            if (bytes == null || bytes.isUnspecified) 0L else bytes.inBytes.coerceAtLeast(0L)
        }
        val playing = playbackLock.withLock { active.values.toSet() }
        val groups = cacheManager.storagesIncludingDisabled.filterIsInstance<TorrentMediaCacheStorage>()
            .flatMap { storage ->
                storage.playbackCacheGroups().values.mapNotNull { entries ->
                    if (entries.any { it !in sizes || it.episodeKey in playing }) return@mapNotNull null
                    PlaybackGroup(storage, entries, entries.sumOf { sizes.getValue(it) })
                }
            }
        val playback = all.filter { it.metadata.autoCached }.sumOf { sizes.getValue(it) }
        return PlaybackCacheSnapshot(playback, sizes.values.sum() - playback, groups)
    }

    suspend fun clear(snapshot: PlaybackCacheSnapshot): Long = cleanupLock.withLock {
        snapshot.groups.sumOf { delete(it) }
    }

    private suspend fun autoClean(config: MediaCacheSettings) {
        val groups = inspect().groups
        val watched = playbackLock.withLock { completed.toSet() }
        val candidates = groups.map { group ->
            val done = group.episodes.all { key ->
                if (key in watched) return@all true
                val subject = key.subject.toIntOrNull() ?: return@all false
                val episode = key.episode.toIntOrNull() ?: return@all false
                collection(subject, episode, allowNetwork = false) == UnifiedCollectionType.DONE
            }
            PlaybackCandidate(group, group.bytes, group.newest, done)
        }
        for (group in cleanupPlan(config, candidates, Clock.System.now().toEpochMilliseconds())) {
            if (settings.first() != config) return
            delete(group)
        }
    }

    private suspend fun delete(group: PlaybackGroup): Long = playbackLock.withLock {
        if (group.episodes.any { it in active.values }) return@withLock 0L
        if (group.storage.deletePlaybackGroup(group.entries)) group.bytes else 0L
    }
}
