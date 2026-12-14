/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.cache.storage

import androidx.datastore.core.DataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.him188.ani.app.domain.media.cache.LocalFileMediaCache
import me.him188.ani.app.domain.media.cache.MediaCache
import me.him188.ani.app.domain.media.cache.engine.TorrentMediaCacheEngine
import me.him188.ani.app.domain.media.resolver.EpisodeMetadata
import me.him188.ani.datasources.api.Media
import me.him188.ani.datasources.api.MediaCacheMetadata
import me.him188.ani.utils.coroutines.IO_
import me.him188.ani.utils.coroutines.RestartableCoroutineScope
import me.him188.ani.utils.logging.debug
import me.him188.ani.utils.logging.error
import me.him188.ani.utils.logging.info
import me.him188.ani.utils.logging.warn
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class TorrentMediaCacheStorage(
    override val mediaSourceId: String,
    private val store: DataStore<List<MediaCacheSave>>,
    private val torrentEngine: TorrentMediaCacheEngine,
    private val shareRatioLimitFlow: Flow<Float>,
    private val displayName: String,
    parentCoroutineContext: CoroutineContext = EmptyCoroutineContext,
) : AbstractDataStoreMediaCacheStorage(mediaSourceId, store, torrentEngine, displayName, parentCoroutineContext) {
    private val statSubscriptionScope = RestartableCoroutineScope(scope.coroutineContext)

    /**
     * Locks access to mutable operations.
     */
    private val lock = Mutex()

    /**
     * App 必须先在启动时候恢复过一次之后才能 refresh caches
     */
    private val requestStartupRestore = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val startupRestored = CompletableDeferred<Unit>()
            val serviceConnected = torrentEngine.isServiceConnected.buffer(Channel.RENDEZVOUS).produceIn(this)

            while (true) {
                select<Unit> {
                    // 如果在 APP 启动时 serviceConnected 状态变了, 忽略处理
                    serviceConnected.onReceive {
                        if (!startupRestored.isCompleted) {
                            logger.warn { "Startup torrent cache restoration is not completed, skip restore on service connected." }
                            return@onReceive
                        }
                        logger.debug { "Refreshing torrent caches on service connection changed, connected: $it." }
                        refreshCache()
                    }

                    requestStartupRestore.onReceive {
                        logger.debug { "Restoring persisted torrent caches on startup." }
                        val allRecovered = refreshCache()
                        torrentEngine.deleteUnusedCaches(allRecovered)
                        startupRestored.complete(Unit)
                    }
                }
            }
        }
    }

    override suspend fun restorePersistedCaches() {
        requestStartupRestore.send(Unit)
    }

    override suspend fun refreshCache(): List<MediaCache> {
        return lock.withLock {
            statSubscriptionScope.restart()
            super.refreshCache()
        }
    }

    override suspend fun restoreFile(
        origin: Media,
        metadata: MediaCacheMetadata,
        reportRecovered: suspend (MediaCache) -> Unit,
    ): MediaCache? = withContext(Dispatchers.IO_) {
        try {
            val cache = super.restoreFile(origin, metadata, reportRecovered)

            when (cache) {
                is TorrentMediaCacheEngine.TorrentMediaCache -> {
                    logger.info { "Cache resumed: $cache, subscribe to media cache stats." }
                    statSubscriptionScope.launch {
                        cache.subscribeStats(shareRatioLimitFlow)
                    }
                }

                else -> {
                    logger.info { "Cache resumed: $cache" }
                }
            }

            cache
        } catch (e: Exception) {
            logger.error(e) { "Failed to restore cache for ${origin.mediaId}" }
            null
        }
    }

    override suspend fun cache(
        media: Media,
        metadata: MediaCacheMetadata,
        episodeMetadata: EpisodeMetadata,
        resume: Boolean
    ): MediaCache {
        return lock.withLock {
            val existing = listFlow.value.firstOrNull { isSameMediaAndEpisode(it, media, metadata) }
            if (existing != null) {
                if (!metadata.autoCached && existing.metadata.autoCached) promoteToManual(existing)
                return@withLock existing
            }

            // Startup restoration is asynchronous. An earlier manual download
            // may already be on disk even when it is not in listFlow yet.
            val persisted = metadataFlow.first().firstOrNull {
                it.origin.mediaId == media.mediaId && it.metadata.subjectId == metadata.subjectId &&
                        it.metadata.episodeId == metadata.episodeId && !it.metadata.autoCached
            }
            val cache = super.cache(media, persisted?.metadata ?: metadata, episodeMetadata, false)
            check(cache is TorrentMediaCacheEngine.TorrentMediaCache)

            statSubscriptionScope.launch {
                cache.subscribeStats(shareRatioLimitFlow)
            }

            cache
        }.also {
            if (resume) {
                it.resume()
            }
        }
    }

    private suspend fun promoteToManual(cache: MediaCache) {
        val manual = cache.metadata.copy(autoCached = false)
        store.updateData { list ->
            list.filterNot { it.engine == engine.engineKey && isSameMediaAndEpisode(cache, it) } +
                    MediaCacheSave(cache.origin, manual, engine.engineKey)
        }
        when (cache) {
            is TorrentMediaCacheEngine.TorrentMediaCache -> cache.metadata = manual
            is LocalFileMediaCache -> cache.metadata = manual
        }
    }

    /** Closing the final file in a torrent can remove the entire directory. */
    suspend fun playbackCacheGroups(): Map<String, List<MediaCache>> = lock.withLock {
        playbackGroupsLocked()
    }

    private suspend fun playbackGroupsLocked(): Map<String, List<MediaCache>> {
        val live = listFlow.value
        if (live.none { it.metadata.autoCached }) return emptyMap()
        val dirs = torrentEngine.cacheDirectories()
        val saved = metadataFlow.first()
        val owners = saved.groupBy { dirs[it.origin.mediaId] }
        // Records missing a DAO entry may still own the same resource under another id.
        val unknown = owners[null].orEmpty().mapTo(mutableSetOf()) { it.origin.download.uri }
        return buildMap {
            for ((dir, group) in live.groupBy { dirs[it.origin.mediaId] }) {
                if (dir.isNullOrBlank()) continue
                val records = owners[dir] ?: continue
                if (records.size != group.size || records.any { !it.metadata.autoCached }) continue
                if (group.all { cache ->
                        cache.metadata.autoCached && !cache.isDeleted.value && cache.origin.download.uri !in unknown &&
                                records.count { isSameMediaAndEpisode(cache, it) } == 1
                    }) put(dir, group)
            }
        }
    }

    /** Revalidate identity and ownership after the caller's age/size calculations. */
    suspend fun deletePlaybackGroup(caches: List<MediaCache>): Boolean = lock.withLock {
        val group = playbackGroupsLocked().values.firstOrNull { live ->
            live.size == caches.size && live.all { item -> caches.any { it === item } }
        } ?: return@withLock false
        group.all { cache -> super.deleteFirst { it === cache } }
    }

    override suspend fun deleteFirst(predicate: (MediaCache) -> Boolean): Boolean = lock.withLock {
        super.deleteFirst(predicate)
    }

    override fun close() {
        torrentEngine.close()
        statSubscriptionScope.close()
        super.close()
    }

}
